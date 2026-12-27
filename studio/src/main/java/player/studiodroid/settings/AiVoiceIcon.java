package player.studiodroid.settings;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.view.View;

import player.studiodroid.R;

/** The assistant's own icon, and around it how a spoken conversation stands. Moves only where something is going on. */
@SuppressLint("ViewConstructor")
final class AiVoiceIcon extends View {
    private static final int AMBER = 0xfff5a524, RED = 0xffe5484d;

    private final AiUi ui;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private Drawable logo;
    private int color;
    private AiVoiceTalk.State state = AiVoiceTalk.State.READY;
    private boolean muted;
    private float level, shown;

    AiVoiceIcon(Context ctx, AiAssistantCatalog.Assistant a) {
        super(ctx);
        ui = new AiUi(ctx);
        color = AiAvatar.color(a);
        logo = ctx.getDrawable(a.icon).mutate();
        if (a.tinted) logo.setTint(ui.text);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
    }

    void show(AiVoiceTalk.State state, boolean muted, float level) {
        this.state = state;
        this.muted = muted;
        this.level = level;
        invalidate();
    }

    static String name(AiVoiceTalk.State s) {
        switch (s) {
            case READY: return "Tap to talk";
            case LOADING: return "Getting ready";
            case LISTENING: return "Listening";
            case HEARING: return "Hearing you";
            case MUTED: return "Muted";
            case THINKING: return "Thinking";
            case WORKING: return "Working in Studio";
            case SPEAKING: return "Speaking";
            case ASKING: return "Needs your OK";
            case SIGN_IN: return "Sign in first";
            default: return "Something's wrong";
        }
    }

    /** What a tap does then. */
    static String tap(AiVoiceTalk.State s, boolean muted) {
        switch (s) {
            case READY: return "Starts the conversation";
            case SPEAKING: return "Cuts in: your turn";
            case ASKING: return "Shows the question";
            case SIGN_IN: return "Opens the chat";
            case ERROR: return "Tries again";
            default: return muted ? "Turns the microphone on" : "Mutes the microphone";
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), mid = w / 2, r = w * 0.36f, line = w * 0.045f;
        double t = SystemClock.uptimeMillis() / 1000.0;
        boolean moving = true;
        shown += (level - shown) * 0.35f;
        fill.setColor(ui.panel);

        // Under the icon: rings going out with a voice.
        if (state == AiVoiceTalk.State.HEARING || state == AiVoiceTalk.State.SPEAKING) {
            int k = state == AiVoiceTalk.State.HEARING ? ui.accent : color;
            float loud = state == AiVoiceTalk.State.HEARING ? 0.35f + 0.65f * shown : (float) (0.6 + 0.4 * Math.sin(t * 9) * Math.sin(t * 3.7));
            fill.setColor(alpha(k, 0.18f));
            c.drawCircle(mid, mid, r + (mid - r) * loud, fill);
            fill.setColor(alpha(k, 0.28f));
            c.drawCircle(mid, mid, r + (mid - r) * loud * 0.55f, fill);
        } else if (state == AiVoiceTalk.State.LISTENING) {
            fill.setColor(alpha(ui.accent, (float) (0.14 + 0.08 * Math.sin(t * 2.4))));
            c.drawCircle(mid, mid, r + (mid - r) * (float) (0.55 + 0.2 * Math.sin(t * 2.4)), fill);
        }
        fill.setColor(ui.panel);
        c.drawCircle(mid, mid, r, fill);

        boolean faint = state == AiVoiceTalk.State.MUTED || state == AiVoiceTalk.State.LOADING || state == AiVoiceTalk.State.SIGN_IN;
        float half = r * 0.56f;
        logo.setBounds(Math.round(mid - half), Math.round(mid - half), Math.round(mid + half), Math.round(mid + half));
        logo.setAlpha(faint ? 105 : 255);
        logo.draw(c);

        stroke.setStrokeWidth(line);
        box.set(mid - r, mid - r, mid + r, mid + r);
        switch (state) {
            case LISTENING:
            case HEARING: ring(c, mid, r, ui.accent); break;
            case SPEAKING: ring(c, mid, r, color); break;
            case ASKING:
                ring(c, mid, r, alpha(AMBER, (float) (0.7 + 0.3 * Math.sin(t * 5))));
                break;
            case ERROR:
                ring(c, mid, r, RED);
                moving = false;
                break;
            case LOADING:
                ring(c, mid, r, ui.wash);
                stroke.setColor(ui.dim);
                c.drawArc(box, (float) (t * 300 % 360), 80, false, stroke);
                break;
            case THINKING:   // three dots, one after another round the icon
                ring(c, mid, r, ui.wash);
                fill.setColor(color);
                for (int i = 0; i < 3; i++) {
                    double a = t * 3.2 - i * 0.42;
                    c.drawCircle(mid + r * (float) Math.cos(a), mid + r * (float) Math.sin(a), line * (1.35f - 0.3f * i), fill);
                }
                break;
            case WORKING:
                ring(c, mid, r, ui.wash);
                stroke.setColor(color);
                for (int i = 0; i < 2; i++) c.drawArc(box, (float) (t * 170 % 360) + 180 * i, 105, false, stroke);
                break;
            default:
                stroke.setStrokeWidth(Math.max(1, line * 0.45f));
                ring(c, mid, r, state == AiVoiceTalk.State.MUTED ? ui.dim : ui.wash);
                moving = false;
        }

        int badge = 0, back = ui.raise;
        switch (state) {
            case READY:
            case LISTENING:
            case HEARING: badge = R.drawable.ic_ai_mic; back = state == AiVoiceTalk.State.READY ? ui.raise : ui.accent; break;
            case MUTED: badge = R.drawable.ic_ai_mic_off; back = RED; break;
            case WORKING: badge = R.drawable.ic_ai_tool; back = color; break;
            case SPEAKING: badge = R.drawable.ic_ai_sound; back = color; break;
            case SIGN_IN: badge = R.drawable.ic_ai_key; break;
            default:
        }
        // At work it can be muted too: it won't listen when it is done.
        if (muted && state != AiVoiceTalk.State.ASKING && state != AiVoiceTalk.State.ERROR && state != AiVoiceTalk.State.SIGN_IN) {
            badge = R.drawable.ic_ai_mic_off;
            back = RED;
        }
        String mark = state == AiVoiceTalk.State.ASKING ? "?" : state == AiVoiceTalk.State.ERROR ? "!" : null;
        if (badge != 0 || mark != null) {
            float b = w * 0.15f, x = mid + r * 0.76f, y = mid + r * 0.76f;
            fill.setColor(ui.panel);
            c.drawCircle(x, y, b * 1.18f, fill);
            fill.setColor(mark == null ? back : "?".equals(mark) ? AMBER : RED);
            c.drawCircle(x, y, b, fill);
            if (mark != null) {
                fill.setColor("?".equals(mark) ? 0xff201500 : Color.WHITE);
                fill.setTextAlign(Paint.Align.CENTER);
                fill.setFakeBoldText(true);
                fill.setTextSize(b * 1.5f);
                c.drawText(mark, x, y - (fill.ascent() + fill.descent()) / 2, fill);
            } else {
                Drawable d = getContext().getDrawable(badge).mutate();
                d.setTint(back == ui.raise ? ui.text : Color.WHITE);
                float i = b * 0.72f;
                d.setBounds(Math.round(x - i), Math.round(y - i), Math.round(x + i), Math.round(y + i));
                d.draw(c);
            }
        }
        if (moving && isShown()) postInvalidateDelayed(33);
    }

    private void ring(Canvas c, float mid, float r, int color) {
        stroke.setColor(color);
        c.drawCircle(mid, mid, r, stroke);
    }

    private static int alpha(int color, float a) {
        return Math.round(255 * Math.max(0, Math.min(1, a))) << 24 | color & 0xffffff;
    }
}
