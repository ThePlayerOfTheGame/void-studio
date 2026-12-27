package player.studiodroid.settings;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;

import player.studiodroid.R;

/** A small circle that fills up as the chat's context does. Full: the assistant compacts. A tap says it in numbers. */
@SuppressLint("ViewConstructor")
final class AiContextRing extends View {
    private final Activity activity;
    private final AiChat chat;
    private final AiUi ui;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int percent = -1;
    private float drawn;

    AiContextRing(Activity activity, AiChat chat) {
        super(activity);
        this.activity = activity;
        this.chat = chat;
        ui = new AiUi(activity);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(ui.px(2.5f));
        setBackground(ui.pressable(Color.TRANSPARENT));
        setOnClickListener(v -> menu());
        update();
    }

    void update() {
        int size = chat.contextSize();
        setVisibility(size > 0 ? VISIBLE : GONE);   // (nothing said yet, or it doesn't tell)
        if (size <= 0) {
            percent = -1;
            return;
        }
        int now = AiContext.percent(chat.contextUsed(), chat.compactsAt(), size);
        if (now == percent) return;
        if (percent < 0) drawn = now;
        percent = now;
        setContentDescription("Context: " + now + "% used");
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        if (percent < 0) return;
        drawn = !android.animation.ValueAnimator.areAnimatorsEnabled() || Math.abs(percent - drawn) < 0.3f ? percent
                : drawn + (percent - drawn) * 0.15f;
        float r = ui.px(7.5f), x = getWidth() / 2f, y = getHeight() / 2f;
        paint.setColor(ui.wash);
        c.drawCircle(x, y, r, paint);
        paint.setColor(percent >= 90 ? ui.bad : percent >= 75 ? 0xffe5a02c : ui.dim);
        if (drawn > 0) c.drawArc(x - r, y - r, x + r, y + r, -90, Math.max(4, drawn * 3.6f), false, paint);
        if (drawn != percent) postInvalidateOnAnimation();
    }

    private void menu() {
        int size = chat.contextSize(), used = chat.contextUsed(), at = chat.compactsAt();
        if (size <= 0) return;
        LinearLayout words = new LinearLayout(activity);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(ui.px(11), ui.px(2), ui.px(11), ui.px(8));
        int left = 100 - AiContext.percent(used, at, size);
        words.addView(ui.text(at == 0 ? left + "% left" : left > 0 ? left + "% until compact" : "Compacts next", 15, ui.text, true));
        TextView t = ui.text(AiContext.tokens(used) + " / " + AiContext.tokens(at == 0 ? size : at) + " tokens", 13, ui.dim, false);
        t.setPadding(0, ui.px(2), 0, 0);
        words.addView(t);
        FrameLayout box = new FrameLayout(activity);   // (not one of the menu's rows)
        box.addView(words);
        AiMenu menu = new AiMenu(activity).title("Context").view(box, ui.px(180));
        String command = chat.compactCommand();
        if (command != null) menu.line().add(R.drawable.ic_ai_compact, "Compact now", () -> {
            if (chat.compactCommand() != null) chat.prompt(command, new ArrayList<>());
        });
        menu.show(this);
    }
}
