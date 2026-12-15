package com.ajun.einkflash;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * 画板 / 文案编辑页：背景为当前取景图（552×768），用四色粒子墨水自由画画、加直线/矩形、写文案。
 * 结果通过静态字段回传给 MainActivity（单进程，避免 Intent 传大图）。
 */
public final class EditorActivity extends Activity implements EditorView.Listener {
    /** 进入前由 MainActivity 设置：当前取景图（550×768 裁切后、出图前）。 */
    public static Bitmap pendingBackground;
    /** 离开后由 MainActivity 读取：合成后的 552×768 图片。 */
    public static Bitmap resultBitmap;
    public static boolean resultOk;

    /** 四色墨色（对应粒子码 黑/白/黄/红，与 ReinkRaster.PARTICLE 一致），按界面顺序「黑 白 黄 红」。 */
    private static final int[] INK_ORDER = {0, 1, 2, 3};
    private static final String[] TOOL_NAMES = {"画笔", "马克笔", "蜡笔", "橡皮", "直线", "矩形", "文字"};
    private static final String[] TOOL_HINTS = {
            "画笔：硬边圆头细笔，适合写字、勾线",
            "马克笔：方形粗笔，适合大面积涂色、标题",
            "蜡笔：颗粒感笔触，适合涂鸦、手绘质感",
            "橡皮：擦掉叠加层，露出底图原色",
            "直线：按住拖动画直线",
            "矩形：按住拖动画矩形框",
            "文字：点空白处新建文案，点已有文字可修改；按住拖动可移动位置"
    };

    private EditorView view;
    private Button[] inkButtons, toolButtons;
    private Button btnUndo, btnRedo, btnTextEdit, btnTextDelete;
    private TextView editorHint, valSize;
    private SeekBar seekSize;
    private int inkIndex = 0;
    private int tool = EditorView.TOOL_PEN;
    private float textSize = 40f;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        resultOk = false;
        resultBitmap = null;
        if (pendingBackground == null) {
            finish();
            return;
        }
        setContentView(R.layout.activity_editor);
        view = findViewById(R.id.editorView);
        editorHint = findViewById(R.id.editorHint);
        valSize = findViewById(R.id.valSize);
        seekSize = findViewById(R.id.seekSize);
        btnUndo = findViewById(R.id.btnEditUndo);
        btnRedo = findViewById(R.id.btnEditRedo);
        btnTextEdit = findViewById(R.id.btnTextEdit);
        btnTextDelete = findViewById(R.id.btnTextDelete);

        view.setBackground(pendingBackground);
        view.setListener(this);
        inkButtons = new Button[]{
                findViewById(R.id.btnInk0), findViewById(R.id.btnInk1),
                findViewById(R.id.btnInk2), findViewById(R.id.btnInk3)};
        toolButtons = new Button[]{
                findViewById(R.id.btnTool0), findViewById(R.id.btnTool1), findViewById(R.id.btnTool2),
                findViewById(R.id.btnTool3), findViewById(R.id.btnTool4), findViewById(R.id.btnTool5),
                findViewById(R.id.btnTool6)};

        for (int i = 0; i < inkButtons.length; i++) {
            final int index = i;
            inkButtons[i].setOnClickListener(v -> selectInk(index));
        }
        for (int i = 0; i < toolButtons.length; i++) {
            final int index = i;
            toolButtons[i].setOnClickListener(v -> selectTool(index));
        }
        findViewById(R.id.btnDrawClear).setOnClickListener(v -> {
            view.clearAll();
            toast("已清空叠加层（可点「撤销」恢复）");
        });
        btnUndo.setOnClickListener(v -> view.undo());
        btnRedo.setOnClickListener(v -> view.redo());
        btnTextEdit.setOnClickListener(v -> {
            EditorView.TextItem item = view.getSelected();
            if (item != null) openTextDialog(item.x, item.y, item);
        });
        btnTextDelete.setOnClickListener(v -> {
            EditorView.TextItem item = view.getSelected();
            if (item != null) {
                view.applyTextEdit(item, item.text, item.size, item.bold, item.color, true);
                toast("已删除文字（可点「撤销」恢复）");
            }
        });
        findViewById(R.id.btnEditCancel).setOnClickListener(v -> {
            resultOk = false;
            setResult(RESULT_CANCELED);
            finish();
        });
        findViewById(R.id.btnEditDone).setOnClickListener(v -> {
            resultBitmap = view.composite();
            resultOk = true;
            setResult(RESULT_OK);
            finish();
        });
        seekSize.setMax(72);
        seekSize.setProgress(8);
        seekSize.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float size = 2 + progress;              // 2–74 px（面板像素）
                view.setStrokeSize(size);
                valSize.setText(String.format(Locale.US, "%.0f px", size));
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) { }
        });
        selectInk(0);
        selectTool(EditorView.TOOL_PEN);
        syncUi();
    }

    @Override
    protected void onDestroy() {
        pendingBackground = null;
        super.onDestroy();
    }

    private void selectInk(int index) {
        inkIndex = index;
        int color = ReinkRaster.PARTICLE[INK_ORDER[index]][0] << 16
                | ReinkRaster.PARTICLE[INK_ORDER[index]][1] << 8 | ReinkRaster.PARTICLE[INK_ORDER[index]][2];
        view.setInkColor(0xff000000 | color);
        for (int i = 0; i < inkButtons.length; i++) inkButtons[i].setSelected(i == inkIndex);
    }

    private void selectTool(int index) {
        tool = index;
        view.setTool(index);
        for (int i = 0; i < toolButtons.length; i++) toolButtons[i].setSelected(i == tool);
        editorHint.setText(TOOL_HINTS[index]);
        syncUi();
    }

    private void syncUi() {
        btnUndo.setEnabled(view != null && view.canUndo());
        btnRedo.setEnabled(view != null && view.canRedo());
        btnUndo.setAlpha(btnUndo.isEnabled() ? 1f : 0.35f);
        btnRedo.setAlpha(btnRedo.isEnabled() ? 1f : 0.35f);
        boolean textMode = tool == EditorView.TOOL_TEXT;
        View actions = findViewById(R.id.textActions);
        actions.setVisibility(textMode && view.hasSelection() ? View.VISIBLE : View.GONE);
    }

    @Override
    public void onStateChanged() {
        syncUi();
    }

    @Override
    public void onTextTap(float x, float y, EditorView.TextItem existing) {
        openTextDialog(x, y, existing);
    }

    /** 文字对话框：内容（多行）、字号（12–84）、粗体、四色墨色；编辑已有文字时可删除。 */
    private void openTextDialog(final float tapX, final float tapY, final EditorView.TextItem existing) {
        final float density = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * density);
        box.setPadding(pad, Math.round(8 * density), pad, 0);

        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setHint("输入文案（可换行）");
        input.setTextSize(16);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setMinLines(2);
        input.setMaxLines(6);
        input.setText(existing != null ? existing.text : "");
        box.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final float[] chosenSize = {existing != null ? existing.size : textSize};
        LinearLayout sizeRow = new LinearLayout(this);
        sizeRow.setOrientation(LinearLayout.HORIZONTAL);
        sizeRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView sizeLabel = new TextView(this);
        sizeLabel.setText("字号");
        sizeLabel.setTextSize(13);
        sizeRow.addView(sizeLabel);
        final SeekBar sizeBar = new SeekBar(this);
        sizeBar.setMax(72);
        sizeBar.setProgress(Math.max(0, Math.min(72, Math.round(chosenSize[0]) - 12)));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sizeRow.addView(sizeBar, barLp);
        final TextView sizeValue = new TextView(this);
        sizeValue.setTextSize(13);
        sizeValue.setText(String.format(Locale.US, "%.0f px", chosenSize[0]));
        sizeRow.addView(sizeValue);
        box.addView(sizeRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sizeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                chosenSize[0] = 12 + progress;
                sizeValue.setText(String.format(Locale.US, "%.0f px", chosenSize[0]));
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) { }
        });

        final CheckBox boldBox = new CheckBox(this);
        boldBox.setText("粗体");
        boldBox.setChecked(existing != null && existing.bold);
        box.addView(boldBox);

        // 墨色选择
        final int[] chosenInk = {existing != null ? inkIndexOf(existing.color) : inkIndex};
        LinearLayout colorRow = new LinearLayout(this);
        colorRow.setOrientation(LinearLayout.HORIZONTAL);
        colorRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView colorLabel = new TextView(this);
        colorLabel.setText("墨色 ");
        colorLabel.setTextSize(13);
        colorRow.addView(colorLabel);
        final Button[] colorChips = new Button[4];
        String[] names = {"黑", "白", "黄", "红"};
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(0, Math.round(36 * density), 1f);
        for (int i = 0; i < 4; i++) {
            final int index = i;
            Button chip = new Button(this);
            chip.setText(names[i]);
            chip.setTextSize(13);
            chip.setAllCaps(false);
            chip.setSelected(i == chosenInk[0]);
            chip.setBackgroundResource(R.drawable.chip_bg);
            chip.setTextColor(getResources().getColorStateList(R.color.chip_text));
            chip.setOnClickListener(v -> {
                chosenInk[0] = index;
                for (int j = 0; j < 4; j++) colorChips[j].setSelected(j == index);
            });
            colorChips[i] = chip;
            colorRow.addView(chip, chipLp);
        }
        box.addView(colorRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "添加文字" : "编辑文字")
                .setView(box)
                .setPositiveButton("确定", (dialog, which) -> {
                    String text = input.getText().toString();
                    if (text.trim().isEmpty()) return;
                    int color = inkColorOf(chosenInk[0]);
                    if (existing == null) {
                        textSize = chosenSize[0];
                        view.addText(new EditorView.TextItem(text, tapX, tapY, color, chosenSize[0], boldBox.isChecked()));
                    } else {
                        view.applyTextEdit(existing, text, chosenSize[0], boldBox.isChecked(), color, false);
                    }
                    syncUi();
                })
                .setNegativeButton("取消", null);
        if (existing != null) {
            builder.setNeutralButton("删除", (dialog, which) -> {
                view.applyTextEdit(existing, existing.text, existing.size, existing.bold, existing.color, true);
                syncUi();
                toast("已删除文字（可点「撤销」恢复）");
            });
        }
        builder.show();
    }

    private static int inkColorOf(int inkIndex) {
        int code = INK_ORDER[inkIndex];
        return 0xff000000 | ReinkRaster.PARTICLE[code][0] << 16
                | ReinkRaster.PARTICLE[code][1] << 8 | ReinkRaster.PARTICLE[code][2];
    }

    private static int inkIndexOf(int color) {
        for (int i = 0; i < 4; i++) if (inkColorOf(i) == color) return i;
        return 0;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
