package player.studiodroid.settings;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Debug builds only: every state of the voice button and every avatar, side by side, drawn by the app's own views. */
public class AiPreviewActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        AiUi ui = new AiUi(this);
        // "--es say WORDS": spoken into files/say.wav, to try voice mode with (played into the emulator's microphone).
        String say = getIntent().getStringExtra("say");
        if (say != null) {
            android.speech.tts.TextToSpeech[] tts = new android.speech.tts.TextToSpeech[1];
            tts[0] = new android.speech.tts.TextToSpeech(this, ok -> tts[0].synthesizeToFile(say, null,
                    new java.io.File(getFilesDir(), "say.wav"), "say"));
        }
        boolean avatars = getIntent().getBooleanExtra("avatars", false);
        GridLayout grid = new GridLayout(this);
        int columns = 3, cell = getResources().getDisplayMetrics().widthPixels / columns;
        grid.setColumnCount(columns);
        AiVoiceTalk.State[] all = AiVoiceTalk.State.values();
        for (int i = 0; i < (avatars ? AiAvatar.NAMES.length : all.length + 1); i++) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL);
            box.setPadding(ui.px(6), ui.px(14), ui.px(6), ui.px(6));
            AiAssistantCatalog.Assistant a = AiAssistantCatalog.ALL.get(avatars ? i % AiAssistantCatalog.ALL.size() : 0);
            String name, tap = "";
            if (avatars) {
                AiAvatar.Picture p = new AiAvatar.Picture(this, ui.px(4));
                p.show(i, AiAvatar.color(a), getDrawable(a.icon));
                box.addView(p, new LinearLayout.LayoutParams(ui.px(84), ui.px(84)));
                name = AiAvatar.NAMES[i];
            } else {
                boolean both = i == all.length;   // muted while it works
                AiVoiceTalk.State s = both ? AiVoiceTalk.State.WORKING : all[i];
                AiVoiceIcon icon = new AiVoiceIcon(this, a);
                icon.show(s, both || s == AiVoiceTalk.State.MUTED, 0.8f);
                box.addView(icon, new LinearLayout.LayoutParams(ui.px(84), ui.px(84)));
                name = both ? "Working, muted" : AiVoiceIcon.name(s);
                tap = AiVoiceIcon.tap(s, both || s == AiVoiceTalk.State.MUTED);
            }
            TextView t = ui.text(name, 14, ui.text, true);
            t.setGravity(Gravity.CENTER);
            box.addView(t);
            TextView n = ui.text(tap, 12, ui.dim, false);
            n.setTypeface(Typeface.SANS_SERIF);
            n.setGravity(Gravity.CENTER);
            box.addView(n);
            GridLayout.LayoutParams p = new GridLayout.LayoutParams();
            p.width = cell;
            grid.addView(box, p);
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(ui.panel);
        scroll.addView(grid);
        setContentView(scroll);
    }
}
