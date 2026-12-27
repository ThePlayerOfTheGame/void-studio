package player.studiodroid.settings;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A spoken conversation with an assistant. The phone turns what the user says into text and reads the answer aloud, so
 * it works with every model. They take turns: the microphone is off while the assistant works or talks, so that it
 * never hears itself. Main thread only.
 */
final class AiVoiceTalk {
    enum State { READY, LOADING, LISTENING, HEARING, MUTED, THINKING, WORKING, SPEAKING, ASKING, SIGN_IN, ERROR }

    /** Rounds without a word (each about five seconds) before the microphone goes off by itself. */
    private static final int QUIET_ROUNDS = 6, QUIET_MS = 30_000, TRIES = 4;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final Activity activity;
    private final AiChat chat;
    private final Runnable changed;
    /** Loudness of the user's voice, 0 to 1. */
    float level;
    /** What was said last, by either; and what went wrong, or null. */
    String asked = "", answer = "", problem;

    private boolean active, muted, listening, heard, ready, sleeping;
    private SpeechRecognizer ears;
    private final AiVoiceChime chime;
    private boolean onDevice = true;
    /** Goes up with every round: what an earlier one still reports doesn't count. */
    private int round, quiet, failed;
    private TextToSpeech mouth;
    private boolean canSpeak, mouthFailed;
    private final List<String> waiting = new ArrayList<>();
    private int saying, sayingIds;
    /** How many sentences of each answer were said, of those since the conversation began. */
    private final Map<AiChat.Item, Integer> said = new IdentityHashMap<>();
    private final Map<AiChat.Item, Boolean> before = new IdentityHashMap<>();
    private boolean working;
    private final Runnable listenSoon = this::listen, watch = this::watch, nothingSaid = this::nothingSaid, noResult = this::noResult;
    /** What it has made of this round so far. */
    private String partly = "";

    AiVoiceTalk(Activity activity, AiChat chat, Runnable changed) {
        this.activity = activity;
        this.chat = chat;
        this.changed = changed;
        chime = new AiVoiceChime(activity);
    }

    boolean active() {
        return active;
    }

    boolean muted() {
        return active && muted;
    }

    /** It muted itself after a while without a word. */
    boolean sleeping() {
        return muted() && sleeping;
    }

    State state() {
        if (problem != null) return State.ERROR;
        if (!active) return State.READY;
        if (chat.state == AiChat.State.SIGN_IN) return State.SIGN_IN;
        if (chat.state == AiChat.State.FAILED) return State.ERROR;
        if (saying > 0) return State.SPEAKING;
        if (chat.asking()) return State.ASKING;
        if (chat.state == AiChat.State.WORKING) return chat.toolNow() != null ? State.WORKING : State.THINKING;
        if (chat.state != AiChat.State.READY) return State.LOADING;
        if (muted) return State.MUTED;
        if (heard) return State.HEARING;
        return ready ? State.LISTENING : State.LOADING;
    }

    /** The icon was tapped. */
    void tap() {
        State s = state();
        if (s == State.READY || s == State.ERROR) {
            start();
        } else if (s == State.SPEAKING) {   // (enough: the user's turn)
            hush();
            muted = sleeping = false;
            if (chat.state == AiChat.State.READY) listen();
        } else {
            muted = !muted;
            sleeping = false;
            quiet = 0;
            if (muted) deaf();
            else listen();
        }
        changed.run();
    }

    private void start() {
        problem = null;
        failed = quiet = 0;
        if (!AiVoice.allowed(activity)) return;
        if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
            problem = "This device has no speech recognition. Installing or turning on the Google app adds it.";
            return;
        }
        if (!active) {
            before.clear();
            said.clear();
            for (AiChat.Item i : chat.items) before.put(i, true);
            asked = answer = "";
            working = chat.state == AiChat.State.WORKING;
        }
        active = true;
        muted = sleeping = ready = false;
        if (chat.state == AiChat.State.OFF || chat.state == AiChat.State.FAILED) chat.start();
        if (mouth == null && !mouthFailed) openMouth();
        listen();
    }

    /** The conversation by voice is over; the chat stays. */
    void end() {
        active = muted = sleeping = false;
        problem = null;
        deaf();
        hush();
        MAIN.removeCallbacks(watch);
        if (mouth != null) mouth.shutdown();
        mouth = null;
        canSpeak = false;
        changed.run();
    }

    boolean silent() {
        return mouthFailed || AiChat.prefs(activity).getBoolean("voiceSilent", true);
    }

    void setSilent(boolean silent) {
        AiChat.prefs(activity).edit().putBoolean("voiceSilent", silent).apply();
        if (silent) hush();
        chatChanged();
        changed.run();
    }

    // ---------------------------------------------------------------- the user's turn
    private void listen() {
        MAIN.removeCallbacks(listenSoon);
        if (!active || muted || listening || saying > 0 || problem != null || chat.state != AiChat.State.READY) return;
        if (ears == null) {
            if (onDevice && Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(activity))
                ears = SpeechRecognizer.createOnDeviceSpeechRecognizer(activity);
            else {
                onDevice = false;
                ears = SpeechRecognizer.createSpeechRecognizer(activity);
            }
        }
        listening = true;
        heard = false;
        ears.setRecognitionListener(new Ears(++round));
        Intent how = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.getPackageName())
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        chime.listening(how);
        partly = "";
        MAIN.removeCallbacks(noResult);
        MAIN.removeCallbacks(nothingSaid);
        if (chime.handing()) MAIN.postDelayed(nothingSaid, QUIET_MS);
        ears.startListening(how);
    }

    /** (Handed the sound, the recognizer doesn't end a round by itself.) */
    private void nothingSaid() {
        if (!listening) return;
        if (!partly.isEmpty()) {   // (in the middle of a long sentence)
            MAIN.postDelayed(nothingSaid, QUIET_MS);
            return;
        }
        quiet = QUIET_ROUNDS;
        misheard(SpeechRecognizer.ERROR_SPEECH_TIMEOUT);
    }

    /** The user stopped speaking a while ago, and nothing came of it. */
    private void noResult() {
        if (!listening) return;
        if (partly.isEmpty()) misheard(SpeechRecognizer.ERROR_NO_MATCH);
        else hears(partly);
    }

    /** The microphone off, at once. */
    private void deaf() {
        MAIN.removeCallbacks(listenSoon);
        round++;
        listening = heard = false;
        level = 0;
        if (ears != null) {
            ears.destroy();
            ears = null;
            chime.over();
        }
    }

    private void again(long after) {
        if (listening) chime.over();
        listening = heard = false;
        level = 0;
        MAIN.removeCallbacks(listenSoon);
        MAIN.postDelayed(listenSoon, after);
        changed.run();
    }

    private void hears(String text) {
        listening = heard = false;
        level = 0;
        quiet = failed = 0;
        asked = text;
        answer = "";
        deaf();
        chat.prompt(text, new ArrayList<>(), true);
        changed.run();
    }

    private void misheard(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                failed = 0;
                if (++quiet >= QUIET_ROUNDS) {
                    muted = sleeping = true;
                    deaf();
                    changed.run();
                } else {
                    again(150);
                }
                return;
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                trouble("The speech recognition on this device isn't allowed to use the microphone.");
                return;
            default:
        }
        Log.w("StudioDroid", "speech recognition error " + error + (onDevice ? " (on the device)" : ""));
        deaf();
        if ((error == SpeechRecognizer.ERROR_AUDIO || error == SpeechRecognizer.ERROR_CLIENT) && chime.refuse()) {
            again(100);
        } else if (onDevice) {   // (it may not have the language: the other one knows more)
            onDevice = false;
            again(100);
        } else if (++failed < TRIES) {
            again(500L * failed);
        } else if (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                || error == SpeechRecognizer.ERROR_SERVER) {
            trouble("Speech recognition can't reach the internet. Tap to try again.");
        } else {
            trouble("Speech recognition stopped working (" + error + "). Tap to try again.");
        }
    }

    private void trouble(String what) {
        deaf();
        problem = what;
        changed.run();
    }

    private final class Ears implements RecognitionListener {
        private final int mine;

        Ears(int mine) {
            this.mine = mine;
        }

        private String first(Bundle b) {
            ArrayList<String> all = b == null ? null : b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            return all == null || all.isEmpty() || all.get(0) == null ? "" : all.get(0).trim();
        }

        @Override
        public void onReadyForSpeech(Bundle b) {
            if (mine != round) return;
            MAIN.postDelayed(() -> {
                if (mine != round || !listening || !chime.ignored()) return;
                deaf();
                again(100);
            }, 250);
            ready = true;
            changed.run();
        }

        @Override
        public void onBeginningOfSpeech() {
            if (mine != round) return;
            heard = true;
            changed.run();
        }

        @Override
        public void onRmsChanged(float db) {
            if (mine == round) level += (Math.max(0, Math.min(1, (db + 2) / 12)) - level) * 0.5f;
        }

        @Override
        public void onPartialResults(Bundle b) {
            String s = first(b);
            if (mine != round || s.isEmpty()) return;
            heard = true;
            partly = s;
            asked = s;
            answer = "";
            changed.run();
        }

        @Override
        public void onResults(Bundle b) {
            if (mine != round) return;
            String s = first(b);
            if (s.isEmpty()) s = partly;   // (handed the sound, it gives the words before, and nothing at the end)
            if (s.isEmpty()) misheard(SpeechRecognizer.ERROR_NO_MATCH);
            else hears(s);
        }

        @Override
        public void onEndOfSpeech() {
            if (mine != round || !chime.handing()) return;
            chime.enough();
            MAIN.postDelayed(noResult, 1500);
        }

        @Override
        public void onError(int error) {
            if (mine != round) return;
            if (!partly.isEmpty() && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT))
                hears(partly);
            else misheard(error);
        }

        @Override public void onBufferReceived(byte[] b) {}
        @Override public void onEvent(int type, Bundle b) {}
    }

    // ---------------------------------------------------------------- the assistant's turn
    /** The chat went on: what is new in it is said. */
    void chatChanged() {
        if (!active) return;
        boolean busy = chat.state == AiChat.State.WORKING;
        if (busy) working = true;
        boolean done = working && !busy;
        if (busy || done) {
            boolean tagged = false;
            AiChat.Item last = null;
            for (int i = chat.items.size() - 1; i >= 0 && chat.items.get(i).kind != AiChat.Kind.USER; i--) {
                AiChat.Item it = chat.items.get(i);
                if (it.kind != AiChat.Kind.AGENT || before.containsKey(it)) continue;
                if (last == null) last = it;
                tagged |= AiVoiceText.tagged(it.text.toString());
            }
            for (AiChat.Item it : new ArrayList<>(chat.items)) {
                if (it.kind != AiChat.Kind.AGENT || before.containsKey(it)) continue;
                // (Nothing more comes for one that isn't the last.)
                say(it, AiVoiceText.spoken(it.text.toString(), done || it != last));
            }
            if (done && !tagged && last != null) say(last, AiVoiceText.opening(last.text.toString()));
        }
        if (done) {
            working = false;
            AiChat.Item end = chat.items.isEmpty() ? null : chat.items.get(chat.items.size() - 1);
            if (end != null && end.kind == AiChat.Kind.ERROR) answer = end.text.toString();
        }
        if (busy && listening) deaf();   // (something was typed instead)
        if (chat.state == AiChat.State.READY && saying == 0 && !listening) again(done ? 250 : 50);
    }

    private void say(AiChat.Item item, List<String> sentences) {
        Integer n = said.get(item);
        int from = n == null ? 0 : n;
        if (from >= sentences.size()) return;
        for (String s : sentences.subList(from, sentences.size())) speak(s);
        said.put(item, sentences.size());
        answer = String.join(" ", sentences);
    }

    private void openMouth() {
        mouth = new TextToSpeech(activity.getApplicationContext(), status -> MAIN.post(() -> {
            if (mouth == null) return;
            canSpeak = status == TextToSpeech.SUCCESS;
            mouthFailed = !canSpeak;
            List<String> held = new ArrayList<>(waiting);
            waiting.clear();
            saying -= held.size();
            for (String s : held) speak(s);
            chatChanged();
            changed.run();
        }));
        mouth.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) {}
            @Override public void onDone(String id) { MAIN.post(() -> spoke(id)); }
            @Override public void onError(String id) { MAIN.post(() -> spoke(id)); }
        });
    }

    private void speak(String s) {
        if (silent() || mouth == null) return;
        if (listening) deaf();
        chime.aloud();
        saying++;
        if (!canSpeak) {
            waiting.add(s);
            return;
        }
        if (mouth.speak(s, TextToSpeech.QUEUE_ADD, null, String.valueOf(++sayingIds)) != TextToSpeech.SUCCESS) saying--;
        MAIN.removeCallbacks(watch);
        MAIN.postDelayed(watch, 4000);
    }

    private int hushed;

    private void spoke(String id) {
        if (Integer.parseInt(id) <= hushed || saying == 0) return;
        if (--saying == 0) quietNow();
        changed.run();
    }

    /** An engine that never says it is done must not end the conversation. */
    private void watch() {
        if (saying == 0 || mouth == null) return;
        if (canSpeak && !mouth.isSpeaking()) {
            hushed = sayingIds;
            saying = 0;
            quietNow();
            changed.run();
        } else {
            MAIN.postDelayed(watch, 2000);
        }
    }

    private void quietNow() {
        if (chat.state == AiChat.State.READY) again(300);
    }

    private void hush() {
        hushed = sayingIds;
        saying = 0;
        waiting.clear();
        if (mouth != null && canSpeak) mouth.stop();
    }
}
