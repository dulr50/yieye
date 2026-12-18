package com.yieye.xiangqi;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;

import androidx.core.app.NotificationCompat;

import java.nio.ByteBuffer;
import java.util.HashMap;

public class AnalysisService extends Service {
    private static final String TAG = "AnalysisService";
    private static final String CHANNEL_ID = "AnalysisChannel";

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private Handler handler = new Handler();
    private WindowManager windowManager;
    private int screenWidth, screenHeight, screenDensity;

    private String lastResult = "";
    private String[][] confirmedBoard = null; // 已确认的稳定盘面（屏幕坐标系）
    private String confirmedTurn = null;      // 已确认盘面下轮到谁："w" 红方 / "b" 黑方
    private String[][] pendingBoard = null;   // 待连续两帧确认的候选盘面
    private String mySide = null;             // 已锁定的我方颜色（屏幕底部一方）
    private int orientationFlipVotes = 0;     // 连续指向相反方向的合法帧计数
    private String lastPublishedFen = "";     // 最近一次触发状态更新的 FEN，用于去重与失败重试
    private boolean lastParseValid = false;   // 上一次识别是否有效，避免无效画面下重复跑 YOLO
    private EngineHelper engineHelper;
    private boolean isRunning = false;
    private volatile boolean isAnalyzing = false;
    private long lastAnalyzeStartTime = 0;
    private long[] lastCroppedHash = null; // 上一次裁剪图片的感知哈希
    private boolean hasLastCroppedHash = false;
    private static final int PHASH_SIZE = 32; // 感知哈希采样网格 32x32 = 1024 bit
    private static final int PHASH_THRESHOLD = 2; // 汉明距离阈值，小于等于此值认为相同
    private static final long CAPTURE_INTERVAL_MS = 3000; // 稳定状态下的截屏间隔
    private static final long CONFIRM_RETRY_MS = 300; // 待确认/方向复核时的快速重拍间隔
    private static final long ANALYZE_RETRY_MS = 1000; // 分析启动失败后的重试间隔
    private int calcDepth = 14;

    private volatile boolean stopTriggeredForCurrentAnalysis = false;
    private static final int STOP_SCORE = 2000; // 分数超过该阈值提前终止搜索 (Windows: StopScore)
    private static final double ENGINE_STEP_TIME_SEC = 5.0; // 每步引擎最长思考时间 (Windows: EngineStepTime)

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        startForeground(1, getNotification());

        windowManager = (WindowManager) getApplicationContext().getSystemService(WINDOW_SERVICE);
        DisplayMetrics metrics = new DisplayMetrics();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.getCurrentWindowMetrics(); // Warming up
        }
        windowManager.getDefaultDisplay().getRealMetrics(metrics);
        screenWidth = metrics.widthPixels;
        screenHeight = metrics.heightPixels;
        screenDensity = metrics.densityDpi;

        engineHelper = new EngineHelper(this, new HashMap<>());
        engineHelper.bestMoveEvent = (sourceFen, bestMove, ponderMove) -> {
            long engineTime = System.currentTimeMillis() - lastAnalyzeStartTime;
            if (sourceFen != null && !sourceFen.isEmpty()) {
                String chinaMove = (bestMove != null && bestMove.length() >= 4) ? Utils.fenToChina(this, sourceFen, bestMove) : getString(R.string.unknown);
                String chinaMove2 = (ponderMove != null && ponderMove.length() >= 4) ? Utils.fenToChina(this, sourceFen, ponderMove) : getString(R.string.none_ponder);

                String turnStr = sourceFen.contains(" w ") ? getString(R.string.turn_red) : getString(R.string.turn_black);
                String displayStr = turnStr + "\n" +
                        getString(R.string.recommend) + chinaMove + " (" + (bestMove != null ? bestMove : "none") + ") + " + getString(R.string.time_consumed) + engineTime/100/10f + "s\n" +
                        getString(R.string.ponder) + chinaMove2 + " (" + (ponderMove != null ? ponderMove : "none") + ")";
                LogUtil.d(TAG, getString(R.string.log_best_move, engineTime, displayStr));

                lastResult = displayStr;
                // 1. 更新悬浮窗
                FloatWindowManager.getInstance(this).updateMove(displayStr);

                // 2. 发送广播给 Activity
                Intent intentBroadcast = new Intent("com.example.CHESS_RESULT");
                intentBroadcast.putExtra("displayStr", displayStr);
                sendBroadcast(intentBroadcast);
            }
            // 延迟 0.5 秒后再允许下一次分析，给 UI 留出反应时间并降低功耗
            handler.postDelayed(() -> isAnalyzing = false, 500);
        };
        engineHelper.infoEvent = (cmd, infos) -> {
            // 对齐 Windows StopScore/StopWhenMate：一旦分数已经足够大或已经出现绝杀，
            // 不必再等满深度/满时间，直接提前终止搜索并使用当前的 pv 作为结果
            if (stopTriggeredForCurrentAnalysis) return;
            try {
//                if (infos.containsKey("mate")) {
//                    if (Integer.parseInt(infos.get("mate")) > 0) {
//                        stopTriggeredForCurrentAnalysis = true;
//                        LogUtil.i(TAG, "检测到必胜的绝杀，提前终止搜索");
//                        engineHelper.sendCommand("stop");
//                    }
//                } else if (infos.containsKey("score")) {
//                    if (Integer.parseInt(infos.get("score")) > STOP_SCORE) {
//                        stopTriggeredForCurrentAnalysis = true;
//                        LogUtil.i(TAG, "分数已超过 " + STOP_SCORE + "，提前终止搜索");
//                        engineHelper.sendCommand("stop");
//                    }
//                }
            } catch (NumberFormatException ignored) {
            }
        };
        engineHelper.init();

        // 显示悬浮窗
        FloatWindowManager.getInstance(this).show();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent resultData = intent.getParcelableExtra("data");
        calcDepth = intent.getIntExtra("depth", 14);

        if (resultCode != 0 && resultData != null) {
            MediaProjectionManager projectionManager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            mediaProjection = projectionManager.getMediaProjection(resultCode, resultData);
            if (mediaProjection != null) {
                // Android 14 强制要求必须先注册 Callback 才能创建 VirtualDisplay
                mediaProjection.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        super.onStop();
                        isRunning = false;
                        if (virtualDisplay != null) virtualDisplay.release();
                    }
                }, handler);
                startCaptureLoop();
            }
        }
        return START_NOT_STICKY;
    }

    private void startCaptureLoop() {
        isRunning = true;
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2);
        virtualDisplay = mediaProjection.createVirtualDisplay("ScreenCapture",
                screenWidth, screenHeight, screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(), null, null);

        handler.post(captureRunnable);
    }

    private Runnable captureRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isRunning) return;

            if (isAnalyzing) {
                // 功耗优化：缩短超时检查，防止后台持续高能耗
                if (System.currentTimeMillis() - lastAnalyzeStartTime > 18000) {
                    LogUtil.w(TAG, getString(R.string.log_analyze_timeout));
                    isAnalyzing = false;
                }
            }

            if (!isAnalyzing) {
                captureAndAnalyze();
            }

            long delay = CAPTURE_INTERVAL_MS;
            if (lastParseValid && (pendingBoard != null || orientationFlipVotes > 0)) {
                delay = CONFIRM_RETRY_MS; // 缩短待确认/方向复核的等待，尽快开始分析
            } else if (confirmedTurn != null && lastPublishedFen.isEmpty()) {
                delay = ANALYZE_RETRY_MS;
            }
            handler.postDelayed(this, delay);
        }
    };

    private void captureAndAnalyze() {
        long startTime = System.currentTimeMillis();
        Image image = imageReader.acquireLatestImage();
        if (image == null) return;

        Bitmap bitmap = null;
        try {
            isAnalyzing = true;
            lastAnalyzeStartTime = System.currentTimeMillis();

            Image.Plane[] planes = image.getPlanes();
            ByteBuffer buffer = planes[0].getBuffer();
            int pixelStride = planes[0].getPixelStride();
            int rowStride = planes[0].getRowStride();
            int rowPadding = rowStride - pixelStride * screenWidth;

            bitmap = Bitmap.createBitmap(screenWidth + rowPadding / pixelStride, screenHeight, Bitmap.Config.ARGB_8888);
            bitmap.copyPixelsFromBuffer(buffer);
            long captureTime = System.currentTimeMillis() - startTime;


            // 使用 OpenCV 进行棋盘识别与裁剪
            long detectStart = System.currentTimeMillis();
            Bitmap cropped = ChessBoardParser.smartCrop(this, bitmap);

            long detectTime = System.currentTimeMillis() - detectStart;

            if (cropped == null) {
                LogUtil.d(TAG, getString(R.string.log_no_board_found, captureTime, detectTime));
                isAnalyzing = false;
            } else {
                // 感知哈希对比：如果裁剪后的图片与上一次相同，跳过后续分析
                long[] croppedHash = computePHash(cropped);
                if (hasLastCroppedHash) {
                    int dist = hammingDistance(croppedHash, lastCroppedHash);
                    LogUtil.d(TAG, "感知哈希差异: " + dist);
                    if (dist <= PHASH_THRESHOLD) {
                        if (lastParseValid && pendingBoard != null && orientationFlipVotes == 0) {
                            // 连续两帧同画面，直接确认待定盘面，不再重复跑 YOLO
                            LogUtil.i(TAG, "连续两帧画面一致，确认待定盘面");
                            lastCroppedHash = croppedHash;
                            cropped.recycle();
                            confirmPendingBoard();
                            return;
                        }
                        if (!(lastParseValid && orientationFlipVotes > 0)) {
                            LogUtil.d(TAG, "裁剪图片与上一次相同，跳过分析");
                            lastCroppedHash = croppedHash;
                            cropped.recycle();
                            isAnalyzing = false;
                            return;
                        }
                        // 方向待复核：继续解析累计连续反向帧数
                    }
                }
                lastCroppedHash = croppedHash;
                hasLastCroppedHash = true;

                long parseStart = System.currentTimeMillis();
                ChessBoardParser.parse(this, cropped, (grid, orientation) -> {
                    long parseTime = System.currentTimeMillis() - parseStart;
                    if (grid == null || orientation == null) {
                        lastParseValid = false;
                        LogUtil.w(TAG, String.format("未能识别有效局面 (识别耗时: %dms)，忽略该帧", parseTime));
                        isAnalyzing = false;
                        return;
                    }
                    lastParseValid = true;
                    LogUtil.d(TAG, getString(R.string.log_fen_recognized,
                            Utils.boardToFen(grid, orientation, orientation), captureTime, detectTime, parseTime));
                    onBoardRecognized(grid, orientation);
                });
            }

        } catch (Exception e) {
            LogUtil.e(TAG, "Capture error", e);
            isAnalyzing = false;
        } finally {
            image.close();
            if (bitmap != null) bitmap.recycle();
        }
    }

    private void onBoardRecognized(String[][] grid, String orientation) {
        // 1. 方向锁定：首次锁定；单帧反向视为误识别忽略；连续两帧反向才重新锁定并整体重同步
        if (mySide == null) {
            mySide = orientation;
            orientationFlipVotes = 0;
            LogUtil.i(TAG, getString(R.string.auto_identify_side) + sideName(mySide) + getString(R.string.screen_bottom));
        } else if (!mySide.equals(orientation)) {
            orientationFlipVotes++;
            if (orientationFlipVotes < 2) {
                LogUtil.w(TAG, "识别方向与已锁定方向不一致，疑似误识别，忽略该帧");
                isAnalyzing = false;
                return;
            }
            mySide = orientation;
            orientationFlipVotes = 0;
            confirmedBoard = null;
            confirmedTurn = null;
            pendingBoard = null;
            lastPublishedFen = "";
            LogUtil.i(TAG, getString(R.string.auto_identify_side) + sideName(mySide) + getString(R.string.screen_bottom));
        } else {
            orientationFlipVotes = 0;
        }

        // 2. 首次识别 / 方向切换后：需要连续两帧一致的合法盘面才确认
        if (confirmedBoard == null) {
            if (pendingBoard != null && boardsEqual(pendingBoard, grid)) {
                resync(grid, "首次识别");
            } else {
                pendingBoard = grid;
                LogUtil.i(TAG, "等待连续两帧一致的盘面以确认初始局面");
                isAnalyzing = false;
            }
            return;
        }

        // 3. 与已确认盘面一致：无变化
        if (boardsEqual(confirmedBoard, grid)) {
            pendingBoard = null;
            if (lastPublishedFen.isEmpty() && confirmedTurn != null) {
                // 上次分析未能启动，重试
                applyState(confirmedBoard, confirmedTurn);
            } else {
                isAnalyzing = false;
            }
            return;
        }

        // 4. 仅接受与已确认盘面之间唯一的合法单步走棋，并据此推算行棋方（可自动纠错）
        Utils.LegalMove move = Utils.findSingleLegalMove(confirmedBoard, grid, "w".equals(mySide));
        if (move != null) {
            String newTurn = "w".equals(move.moverSide) ? "b" : "w";
            LogUtil.i(TAG, String.format("确认合法走棋: (%d,%d)->(%d,%d) %s走子，下一手轮到%s",
                    move.from.x, move.from.y, move.to.x, move.to.y,
                    sideName(move.moverSide), sideName(newTurn)));
            confirmedBoard = grid;
            pendingBoard = null;
            applyState(grid, newTurn);
            return;
        }

        // 5. 非单步变化（识别错误 / 多步变化 / 新开局）：记录候选，连续两帧一致才重同步
        if (pendingBoard != null && boardsEqual(pendingBoard, grid)) {
            resync(grid, "连续两帧一致的非单步变化");
        } else {
            pendingBoard = grid;
            LogUtil.i(TAG, "盘面变化不是唯一合法单步走棋，等待下一帧确认");
            isAnalyzing = false;
        }
    }

    private void confirmPendingBoard() {
        if (pendingBoard == null) {
            isAnalyzing = false;
            return;
        }
        if (confirmedBoard != null && boardsEqual(confirmedBoard, pendingBoard)) {
            pendingBoard = null;
            isAnalyzing = false;
            return;
        }
        if (confirmedBoard == null) {
            resync(pendingBoard, "首次识别");
        } else {
            resync(pendingBoard, "连续两帧一致的非单步变化");
        }
    }

    private void resync(String[][] grid, String reason) {
        confirmedBoard = grid;
        pendingBoard = null;
        String turn;
        if (Utils.isInitialBoard(grid, "w".equals(mySide))) {
            turn = "w";
            LogUtil.i(TAG, "重同步(" + reason + ")：标准初始局面，轮到红方");
        } else {
            turn = mySide;
            LogUtil.i(TAG, "重同步(" + reason + ")：无法确定行棋方，默认我方(" + sideName(mySide) + ")先走，等待下一次走棋推算");
        }
        applyState(grid, turn);
    }

    private void applyState(String[][] board, String turn) {
        String finalFen = Utils.boardToFen(board, mySide, turn) + " - - 0 1";
        confirmedTurn = turn;
        if (finalFen.equals(lastPublishedFen)) {
            isAnalyzing = false;
            return;
        }
        lastPublishedFen = finalFen;
        LogUtil.i(TAG, "局面与行棋方确认: " + finalFen);

        if (turn.equals(mySide)) {
            LogUtil.i(TAG, String.format(getString(R.string.board_change_my_turn), sideName(turn)));
            FloatWindowManager.getInstance(this).updateMove(getString(R.string.analyzing));
            stopTriggeredForCurrentAnalysis = false;
            boolean started = engineHelper.startAnalyze(finalFen, ENGINE_STEP_TIME_SEC, calcDepth);
            LogUtil.i(TAG, "started=" + started);
            if (!started) {
                // 保留已确认盘面与行棋方，下一帧重试分析
                lastPublishedFen = "";
                isAnalyzing = false;
                lastCroppedHash = null;
                hasLastCroppedHash = false;
            }
        } else {
            LogUtil.i(TAG, String.format(getString(R.string.board_change_oppo_turn), sideName(turn)));
            FloatWindowManager.getInstance(this).updateMove(getString(R.string.waiting));
            isAnalyzing = false;
        }
    }

    private static boolean boardsEqual(String[][] a, String[][] b) {
        if (a == null || b == null) return false;
        for (int x = 0; x < 9; x++) {
            for (int y = 0; y < 10; y++) {
                String va = a[x][y];
                String vb = b[x][y];
                if (va == null ? vb != null : !va.equals(vb)) return false;
            }
        }
        return true;
    }

    private String sideName(String side) {
        return "w".equals(side) ? getString(R.string.side_red) : getString(R.string.side_black);
    }

    /**
     * 计算图片的感知哈希 (aHash)：
     * 缩放到 PHASH_SIZE x PHASH_SIZE 灰度图，求平均灰度，
     * 每个像素大于等于平均值为 1，否则为 0，得到 PHASH_SIZE*PHASH_SIZE 位哈希（用 long[] 存储）。
     */
    private long[] computePHash(Bitmap bitmap) {
        int n = PHASH_SIZE * PHASH_SIZE;
        Bitmap scaled = Bitmap.createScaledBitmap(bitmap, PHASH_SIZE, PHASH_SIZE, true);
        int[] pixels = new int[n];
        scaled.getPixels(pixels, 0, PHASH_SIZE, 0, 0, PHASH_SIZE, PHASH_SIZE);
        if (scaled != bitmap) scaled.recycle();

        int[] gray = new int[n];
        long sum = 0;
        for (int i = 0; i < n; i++) {
            int p = pixels[i];
            int r = (p >> 16) & 0xFF;
            int g = (p >> 8) & 0xFF;
            int b = p & 0xFF;
            gray[i] = (r * 299 + g * 587 + b * 114) / 1000;
            sum += gray[i];
        }
        long avg = sum / n;

        long[] hash = new long[(n + 63) / 64];
        for (int i = 0; i < n; i++) {
            if (gray[i] >= avg) {
                hash[i >> 6] |= (1L << (i & 63));
            }
        }
        return hash;
    }

    /**
     * 计算两个哈希的汉明距离（不同位的数量）。
     */
    private int hammingDistance(long[] a, long[] b) {
        int dist = 0;
        for (int i = 0; i < a.length; i++) {
            dist += Long.bitCount(a[i] ^ b[i]);
        }
        return dist;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel serviceChannel = new NotificationChannel(
                    CHANNEL_ID, "Analysis Service Channel",
                    NotificationManager.IMPORTANCE_LOW); // Reduced importance can sometimes help with power keeper
            NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.createNotificationChannel(serviceChannel);
            }
        }
    }

    private Notification getNotification() {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.service_notification_title))
                .setContentText(getString(R.string.service_notification_text))
                .setSmallIcon(R.mipmap.ic_launcher)
                .build();
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        if (virtualDisplay != null) virtualDisplay.release();
        if (mediaProjection != null) mediaProjection.stop();
        if (engineHelper != null) engineHelper.stopAnalyze();
        if (engineHelper != null) engineHelper.stop();
        ChessBoardParser.clearCropCache();
        FloatWindowManager.getInstance(this).hide();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
