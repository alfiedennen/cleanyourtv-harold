package road.harold.upnext;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.voice.VoiceInteractionSession;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * One press of the mic button: listen, send the audio to the hub (which runs it through Home Assistant's
 * "Harold" pipeline, the same as the Echos), then show what was heard and say Harold's reply on the TV.
 *
 * It looks like a film's lower third in the house's studio style (warm off-black, amber, Instrument Serif
 * with IBM Plex Sans captions): a fade up from the bottom of the picture, a live waveform that scrolls like
 * tape while you speak (Harold's memoirs were on a Grundig reel-to-reel), then your words and his reply.
 *
 * The remote has no "stopped talking" signal we can see, so the end of speech is found by level: listening
 * stops after a second of quiet once speech has started, after 10 seconds in all, or after 5 seconds if
 * nothing is said. Back closes it.
 */
final class HaroldSession extends VoiceInteractionSession {
    private static final int AMBER = Color.rgb(192, 138, 74);       // #c08a4a, the studio theme's accent
    private static final int INK = Color.rgb(26, 24, 20);           // #1a1814
    private static final int CREAM = Color.rgb(239, 230, 214);
    private static final int RATE = 16_000;
    private static final int FRAME = RATE / 20;                     // 50 ms of samples
    private static final int QUIET_FRAMES_TO_STOP = 20;
    private static final int MAX_FRAMES = 200;
    private static final int NO_SPEECH_FRAMES = 100;
    /** Harold's reply, relative to the TV's volume: full scale was too loud over a film (2026-10-24). */
    private static final float REPLY_VOLUME = 0.55f;
    private static Typeface serif, serifItalic, caption;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager audio;
    private View scrim;
    private LinearLayout content;
    private TextView state, heard, reply;
    private Tape tape;
    private volatile boolean active;
    private MediaPlayer player;
    private AudioFocusRequest focus;

    HaroldSession(Context context) {
        super(context);
        audio = context.getSystemService(AudioManager.class);
        if (serif == null) {
            serif = Typeface.createFromAsset(context.getAssets(), "fonts/InstrumentSerif-Regular.ttf");
            serifItalic = Typeface.createFromAsset(context.getAssets(), "fonts/InstrumentSerif-Italic.ttf");
            caption = new Typeface.Builder(context.getAssets(), "fonts/IBMPlexSans.ttf")
                    .setFontVariationSettings("'wght' 600").build();
        }
    }

    @Override
    public View onCreateContentView() {
        FrameLayout root = new FrameLayout(getContext());

        scrim = new View(getContext());
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[]{
                Color.argb(240, 26, 24, 20), Color.argb(200, 26, 24, 20), Color.argb(0, 26, 24, 20)}));
        root.addView(scrim, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360), Gravity.BOTTOM));

        content = new LinearLayout(getContext());
        content.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = new LinearLayout(getContext());
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text("HAROLD", caption, 12, AMBER);
        name.setLetterSpacing(0.28f);
        top.addView(name);
        View rule = new View(getContext());
        rule.setBackgroundColor(AMBER);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(dp(28), dp(1));
        rp.setMargins(dp(14), 0, dp(14), 0);
        top.addView(rule, rp);
        state = text("", serifItalic, 19, Color.argb(190, 239, 230, 214));
        top.addView(state);
        content.addView(top);

        tape = new Tape(getContext());
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(dp(560), dp(56));
        tp.topMargin = dp(16);
        content.addView(tape, tp);

        heard = text("", serifItalic, 24, Color.argb(165, 239, 230, 214));
        heard.setPadding(0, dp(10), 0, 0);
        content.addView(heard);
        reply = text("", serif, 38, CREAM);
        reply.setLineSpacing(0, 1.04f);
        reply.setMaxLines(4);
        reply.setEllipsize(TextUtils.TruncateAt.END);
        reply.setPadding(0, dp(4), 0, 0);
        content.addView(reply);

        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        cp.setMargins(dp(96), 0, dp(200), dp(60));
        root.addView(content, cp);
        return root;
    }

    @Override
    public void onShow(Bundle args, int flags) {
        super.onShow(args, flags);
        active = true;
        tape.clear();
        show("listening", "", "");
        tape.setVisibility(View.VISIBLE);
        tape.setAlpha(1f);
        scrim.setAlpha(0f);
        scrim.animate().alpha(1f).setDuration(220).start();
        content.setAlpha(0f);
        content.setTranslationY(dp(18));
        content.animate().alpha(1f).translationY(0).setDuration(280)
                .setInterpolator(new DecelerateInterpolator()).start();
        duck(true);
        new Thread(this::listenAndAsk, "harold-voice").start();
    }

    @Override
    public void onBackPressed() {
        dismiss();
    }

    @Override
    public void onHide() {
        active = false;
        main.removeCallbacksAndMessages(null);
        tape.animate().cancel();
        stopPlayer();
        duck(false);
        super.onHide();
    }

    private void listenAndAsk() {
        // The search screen is in front: what's said is a title to look for, not a question for Harold.
        SearchActivity search = SearchActivity.front();
        if (search != null) main.post(() -> show("say a film or show", "", ""));
        byte[] pcm;
        try {
            pcm = listen();
        } catch (SecurityException e) {
            finish("I can't hear you: the microphone permission isn't granted.", 4000);
            return;
        }
        if (!active) return;
        if (pcm == null) {
            finish("I didn't catch that.", 2500);
            return;
        }
        if (search != null) {
            hearForSearch(search, pcm);
            return;
        }
        main.post(this::thinking);
        try {
            String hub = getContext().getString(R.string.hub_url);
            JSONObject r = new JSONObject(new String(postAudio(hub + "/api/tv/voice?rate=" + RATE, pcm), "UTF-8"));
            if (!active) return;
            String said = r.optString("heard"), answer = r.optString("reply");
            String clip = r.isNull("audio") ? null : r.optString("audio", null);
            if (said.isEmpty()) {
                finish("I didn't catch that.", 2500);
                return;
            }
            main.post(() -> {
                answer("“" + said + "”", answer.isEmpty() ? "Done." : answer);
                if (clip != null) play(hub + clip, answer);
                else hideAfter(answer.isEmpty() ? 1800 : readingTime(answer));
            });
        } catch (Exception e) {
            finish("I can't reach the house just now.", 3000);
        }
    }

    /** Speech to text only (the hub's /api/tv/hear), then the search screen looks it up; no reply is spoken. */
    private void hearForSearch(SearchActivity search, byte[] pcm) {
        main.post(() -> show("searching", "", ""));
        try {
            String hub = getContext().getString(R.string.hub_url);
            JSONObject r = new JSONObject(new String(postAudio(hub + "/api/tv/hear?rate=" + RATE, pcm), "UTF-8"));
            if (!active) return;
            String said = r.optString("heard").trim();
            if (said.isEmpty()) {
                finish("I didn't catch that.", 2500);
                return;
            }
            main.post(() -> {
                search.voiceSearch(said);
                answer("", "“" + said + "”");
                hideAfter(900);
            });
        } catch (Exception e) {
            finish("I can't reach the house just now.", 3000);
        }
    }

    /** Records until the speaker stops; null if nothing was said. Feeds the tape as it goes. */
    private byte[] listen() {
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, FRAME * 8));
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            rec.release();
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        short[] buf = new short[FRAME];
        byte[] bytes = new byte[FRAME * 2];
        double noise = -1;
        boolean speaking = false;
        int quiet = 0;
        rec.startRecording();
        try {
            for (int f = 0; f < MAX_FRAMES && active; f++) {
                int n = rec.read(buf, 0, FRAME);
                if (n <= 0) break;
                double sum = 0;
                for (int i = 0; i < n; i++) {
                    sum += (double) buf[i] * buf[i];
                    bytes[2 * i] = (byte) buf[i];
                    bytes[2 * i + 1] = (byte) (buf[i] >> 8);
                }
                out.write(bytes, 0, n * 2);
                double rms = Math.sqrt(sum / n);
                // 30–75 dB of a 16-bit signal onto the tape's 0–1
                float level = (float) Math.max(0, Math.min(1, (20 * Math.log10(rms + 1) - 30) / 45));
                main.post(() -> tape.add(level));
                if (f < 6) {                                   // the first 300 ms set the room's level
                    noise = noise < 0 ? rms : Math.min(noise, rms);
                    continue;
                }
                double loud = Math.max(noise * 3, 300);
                if (rms > loud) {
                    speaking = true;
                    quiet = 0;
                } else if (speaking && ++quiet >= QUIET_FRAMES_TO_STOP) {
                    break;
                }
                if (!speaking && f >= NO_SPEECH_FRAMES) return null;
            }
        } finally {
            rec.stop();
            rec.release();
        }
        return speaking ? out.toByteArray() : null;
    }

    private void thinking() {
        show("thinking", "", "");
        breathe(true);
    }

    private void answer(String said, String answer) {
        tape.animate().cancel();
        tape.animate().alpha(0f).setDuration(200).withEndAction(() -> tape.setVisibility(View.GONE)).start();
        show("", said, answer);
        for (View v : new View[]{heard, reply}) {
            v.setAlpha(0f);
            v.setTranslationY(dp(10));
        }
        heard.animate().alpha(1f).translationY(0).setDuration(260).setInterpolator(new DecelerateInterpolator()).start();
        reply.animate().alpha(1f).translationY(0).setStartDelay(120).setDuration(320)
                .setInterpolator(new DecelerateInterpolator()).start();
    }

    private void finish(String message, long ms) {
        main.post(() -> {
            answer("", message);
            reply.setTextColor(Color.argb(200, 239, 230, 214));
            hideAfter(ms);
        });
    }

    /** The tape dims and brightens slowly while Harold thinks. */
    private void breathe(boolean down) {
        tape.animate().alpha(down ? 0.3f : 0.8f).setDuration(700).withEndAction(() -> {
            if (active && "thinking".contentEquals(state.getText())) breathe(!down);
        }).start();
    }

    private void play(String url, String answer) {
        stopPlayer();
        player = new MediaPlayer();
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
        player.setVolume(REPLY_VOLUME, REPLY_VOLUME);
        player.setOnPreparedListener(MediaPlayer::start);
        player.setOnCompletionListener(mp -> hideAfter(1800));
        player.setOnErrorListener((mp, what, extra) -> {
            hideAfter(readingTime(answer));
            return true;
        });
        try {
            player.setDataSource(url);
            player.prepareAsync();
        } catch (Exception e) {
            hideAfter(readingTime(answer));
        }
    }

    private void stopPlayer() {
        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
    }

    /** Turns down whatever's playing while Harold listens and talks. */
    private void duck(boolean on) {
        if (on) {
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT).build()).build();
            audio.requestAudioFocus(focus);
        } else if (focus != null) {
            audio.abandonAudioFocusRequest(focus);
            focus = null;
        }
    }

    private void hideAfter(long ms) {
        main.postDelayed(this::dismiss, ms);
    }

    /** Fades out, then closes. */
    private void dismiss() {
        main.removeCallbacksAndMessages(null);
        scrim.animate().alpha(0f).setDuration(220).start();
        content.animate().alpha(0f).translationY(dp(10)).setDuration(220).withEndAction(this::hide).start();
    }

    private static long readingTime(String s) {
        return Math.min(12_000, 2500 + 60L * s.length());
    }

    private void show(String s, String h, String r) {
        state.setText(s);
        heard.setText(h);
        heard.setVisibility(h.isEmpty() ? View.GONE : View.VISIBLE);
        reply.setText(r);
        reply.setTextColor(CREAM);
        reply.setVisibility(r.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private static byte[] postAudio(String url, byte[] pcm) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(60_000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(pcm.length);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        try (OutputStream out = c.getOutputStream()) {
            out.write(pcm);
        }
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private TextView text(String s, Typeface face, int sp, int color) {
        TextView t = new TextView(getContext());
        t.setText(s);
        t.setTypeface(face);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setShadowLayer(dp(10), 0, dp(1), Color.argb(150, 0, 0, 0));   // legible over a bright picture
        return t;
    }

    private int dp(int v) {
        return Math.round(v * getContext().getResources().getDisplayMetrics().density);
    }

    /** The waveform: one thin bar per 50 ms of sound, newest on the right, fading out to the left. */
    private static final class Tape extends View {
        private final float[] levels = new float[72];
        private int head;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Tape(Context c) {
            super(c);
            paint.setColor(AMBER);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void clear() {
            java.util.Arrays.fill(levels, 0);
            head = 0;
            invalidate();
        }

        void add(float level) {
            levels[head] = level;
            head = (head + 1) % levels.length;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int n = levels.length;
            float step = getWidth() / (float) n, mid = getHeight() / 2f, d = getResources().getDisplayMetrics().density;
            paint.setStrokeWidth(Math.max(2, step * 0.38f));
            for (int i = 0; i < n; i++) {
                float lv = levels[(head + i) % n];                    // oldest first
                float h = Math.max(1.5f * d, lv * (mid - 2 * d));
                paint.setAlpha((int) (255 * (0.15f + 0.85f * i / (n - 1))));
                float x = step * (i + 0.5f);
                canvas.drawLine(x, mid - h, x, mid + h, paint);
            }
        }
    }
}
