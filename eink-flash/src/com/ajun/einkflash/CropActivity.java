package com.ajun.einkflash;

import android.app.Activity;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.widget.TextView;

import java.util.Locale;

/**
 * 构图调整页：全屏取景框 + 重置 / 取消 / 完成。结果通过静态字段回传给 MainActivity（单进程，避免 Intent 传大图）。
 */
public final class CropActivity extends Activity {
    /** 进入前由 MainActivity 设置：已完成旋转/翻转的工作位图与当前构图状态。 */
    public static Bitmap pendingBitmap;
    public static float pendingCx = 0.5f, pendingCy = 0.5f, pendingZoom = 1f;
    /** 离开后由 MainActivity 读取。 */
    public static boolean resultOk;
    public static float resultCx = 0.5f, resultCy = 0.5f, resultZoom = 1f;

    private CropView cropView;
    private TextView cropInfo;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        resultOk = false;
        if (pendingBitmap == null) {
            finish();
            return;
        }
        setContentView(R.layout.activity_crop);
        cropView = findViewById(R.id.cropView);
        cropInfo = findViewById(R.id.cropInfo);
        cropView.setListener(zoom -> cropInfo.setText(String.format(Locale.US, "缩放 ×%.2f · 单指拖动 / 双指缩放", zoom)));
        cropView.setBitmap(pendingBitmap);
        cropView.setState(pendingCx, pendingCy, pendingZoom);
        findViewById(R.id.btnCropReset).setOnClickListener(v -> cropView.reset());
        findViewById(R.id.btnCropCancel).setOnClickListener(v -> {
            setResult(RESULT_CANCELED);
            finish();
        });
        findViewById(R.id.btnCropDone).setOnClickListener(v -> {
            resultOk = true;
            resultCx = cropView.getCx();
            resultCy = cropView.getCy();
            resultZoom = cropView.getZoom();
            setResult(RESULT_OK);
            finish();
        });
    }
}
