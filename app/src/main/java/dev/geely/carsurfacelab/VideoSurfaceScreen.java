package dev.geely.carsurfacelab;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.car.app.AppManager;
import androidx.car.app.CarToast;
import androidx.car.app.CarContext;
import androidx.car.app.Screen;
import androidx.car.app.SurfaceCallback;
import androidx.car.app.SurfaceContainer;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.CarColor;
import androidx.core.graphics.drawable.IconCompat;
import androidx.car.app.model.Template;
import androidx.car.app.navigation.model.MessageInfo;
import androidx.car.app.navigation.model.NavigationTemplate;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import java.util.Date;

/** v0.5: do NOT Canvas-lock Android Auto's decoder output Surface for idle graphics. */
public final class VideoSurfaceScreen extends Screen implements SurfaceCallback {
    private static final String TAG = "CSL05.Screen";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Rect stable = new Rect(), visible = new Rect();
    private Surface surface;
    private MediaPlayer player;
    private Uri fallbackUri;
    private boolean fallbackPrepared;
    private long fallbackLastSkipUptime = -10000L;
    private long fallbackLastSkipTarget = -1L;
    private boolean servicePlayback, videoMode, closed, screenStarted;
    private boolean controlsVisible;
    private CarIcon rewindTenIcon, forwardTenIcon, playbackSpeedIcon;
    // Host-owned top/bottom action strips usually auto-hide after about 10 s.
    // Remove both app-controlled groups together just before that timeout.
    private static final long CONTROLS_HIDE_MS = 9000L;
    private final Runnable hideControls = () -> {
        if (controlsVisible && !closed) {
            controlsVisible = false;
            record("Car playback controls hidden");
            invalidate();
        }
    };
    private int width, height, sourceGeneration;
    private String errorMessage;

    private final SharedPreferences.OnSharedPreferenceChangeListener selectionListener = (p, key) -> {
        if ("video_uri".equals(key)) {
            handler.post(() -> {
                if (closed) return;
                record("video_uri changed; Surface " + (surface != null && surface.isValid()));
                if (screenStarted && surface != null && surface.isValid()) startSelectedSource();
            });
        } else if ("audio_service_ready".equals(key)) {
            handler.post(() -> {
                if (closed || !screenStarted || surface == null || !surface.isValid() || servicePlayback) return;
                if (p.getString("video_uri", null) == null) return;
                if (PlaybackForegroundService.active() != null) {
                    record("Foreground audio service became ready");
                    startSelectedSource();
                }
            });
        }
    };

    VideoSurfaceScreen(@NonNull CarContext c) {
        super(c);
        c.getCarService(AppManager.class).setSurfaceCallback(this);
        prefs().registerOnSharedPreferenceChangeListener(selectionListener);
        record("CarAppService screen opened");
        getLifecycle().addObserver(new DefaultLifecycleObserver() {
            @Override public void onStart(@NonNull LifecycleOwner owner) {
                screenStarted = true;
                handler.post(() -> {
                    if (!closed && surface != null && surface.isValid()
                            && prefs().getString("video_uri", null) != null) {
                        record("Car screen resumed: restore selected movie");
                        startSelectedSource();
                    }
                });
            }
            @Override public void onStop(@NonNull LifecycleOwner owner) {
                screenStarted = false;
                controlsVisible = false;
                handler.removeCallbacks(hideControls);
                PlaybackForegroundService service = PlaybackForegroundService.active();
                if (servicePlayback && service != null) {
                    service.suspendForCarUi("Car screen stopped / OEM camera or library");
                }
                releasePlayer(true);
                record("Screen stopped; playback position saved");
            }
            @Override public void onDestroy(@NonNull LifecycleOwner owner) {
                closed = true;
                sourceGeneration++;
                prefs().unregisterOnSharedPreferenceChangeListener(selectionListener);
                handler.removeCallbacksAndMessages(null);
                releasePlayer(true);
                surface = null;
                prefs().edit().putBoolean("surface_connected", false).apply();
                c.getCarService(AppManager.class).setSurfaceCallback(null);
                record("Screen destroyed");
            }
        });
    }

    private SharedPreferences prefs() {
        return getCarContext().getSharedPreferences("lab", Context.MODE_PRIVATE);
    }

    /** Short-number icons stay legible on a compact Android Auto action strip. */
    private CarIcon textIcon(String text) {
        if ("−10".equals(text) && rewindTenIcon != null) return rewindTenIcon;
        if ("+10".equals(text) && forwardTenIcon != null) return forwardTenIcon;
        if ("×".equals(text) && playbackSpeedIcon != null) return playbackSpeedIcon;
        Bitmap bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTypeface(android.graphics.Typeface.create(
                android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD));
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(text.length() > 3 ? 32f : 45f);
        canvas.drawText(text, 48f, 63f, p);
        CarIcon icon = new CarIcon.Builder(IconCompat.createWithBitmap(bitmap))
                .setTint(CarColor.DEFAULT).build();
        if ("−10".equals(text)) rewindTenIcon = icon;
        else if ("+10".equals(text)) forwardTenIcon = icon;
        else if ("×".equals(text)) playbackSpeedIcon = icon;
        return icon;
    }

    /** All playback controls are supplied by the Android Auto host. */
    private CarIcon carIcon(int resource) {
        return new CarIcon.Builder(
                IconCompat.createWithResource(getCarContext(), resource)).build();
    }

    private static String speedText(float value) {
        if (value == 1f) return "1×";
        return String.format(java.util.Locale.US, "%s×", value);
    }

    @NonNull @Override public Template onGetTemplate() {
        ActionStrip.Builder header = new ActionStrip.Builder();
        header.addAction(new Action.Builder()
                .setTitle("Видеотека")
                .setOnClickListener(() -> {
                    controlsVisible = false;
                    handler.removeCallbacks(hideControls);
                        getScreenManager().push(new CarLibraryScreen(getCarContext()));
                }).build());

        if (controlsVisible && videoMode) {
            header.addAction(new Action.Builder()
                    .setIcon(textIcon("×"))
                    .setOnClickListener(this::changeSpeedOnSurface).build());
            header.addAction(new Action.Builder()
                    .setIcon(carIcon(android.R.drawable.ic_menu_crop))
                    .setOnClickListener(this::changePictureOnSurface).build());
        }

        NavigationTemplate.Builder template = new NavigationTemplate.Builder()
                .setActionStrip(header.build());

        if (controlsVisible && videoMode) {
            // Three host-owned touch targets. No separate settings Screen:
            // the decoder and foreground service remain alive, and playback
            // does not stop merely because the user wants a different speed.
            ActionStrip strip = new ActionStrip.Builder()
                    .addAction(new Action.Builder()
                            .setIcon(textIcon("−10"))
                            .setOnClickListener(() -> seekOnSurface(-10000)).build())
                    .addAction(new Action.Builder()
                            .setIcon(carIcon(isPlaying() ?
                                    android.R.drawable.ic_media_pause :
                                    android.R.drawable.ic_media_play))
                            .setOnClickListener(() -> {
                                togglePlayback();
                                showControls("Car play/pause action");
                            }).build())
                    .addAction(new Action.Builder()
                            .setIcon(textIcon("+10"))
                            .setOnClickListener(() -> seekOnSurface(10000)).build())
                    .build();
            template.setMapActionStrip(strip);
            // Keep NavigationInfo entirely absent while playing.
            // Android Auto otherwise reserves a large left-hand message card
            // and may recompute the map/Surface viewport while controls show.
            // Playback feedback comes from CarToast and the phone remote.
        } else if (!videoMode || errorMessage != null) {
            // This card is only needed while idle or after a player error,
            // never while a movie is actually displayed.
            String title = errorMessage != null ? "Ошибка воспроизведения" : "Выбери фильм";
            String description = errorMessage != null ? errorMessage :
                    "Открой видеотеку или выбери фильм на телефоне.";
            template.setNavigationInfo(
                    new MessageInfo.Builder(title).setText(description).build());
        }
        return template.build();
    }

    private boolean isPlaying() {
        PlaybackForegroundService service = PlaybackForegroundService.active();
        if (servicePlayback && service != null) return service.playing();
        if (player != null) {
            try { return player.isPlaying(); }
            catch (RuntimeException ignored) {}
        }
        return false;
    }

    private void showControls(String reason) {
        controlsVisible = true;
        record(reason);
        handler.removeCallbacks(hideControls);
        handler.postDelayed(hideControls, CONTROLS_HIDE_MS);
        invalidate();
    }

    private void changeSpeedOnSurface() {
        float[] rates = {0.75f, 1f, 1.25f, 1.5f, 2f};
        float existing = prefs().getFloat("playback_rate",1f);
        int index = 1;
        for (int i = 0; i < rates.length; i++) {
            if (Math.abs(rates[i]-existing) < 0.001f) { index = i; break; }
        }
        float next = rates[(index+1)%rates.length];
        PlaybackForegroundService service = PlaybackForegroundService.active();
        if (service != null) service.changeRate(next);
        else prefs().edit().putFloat("playback_rate", next).apply();
        CarToast.makeText(getCarContext(), "Скорость " + speedText(next),
                CarToast.LENGTH_SHORT).show();
        showControls("Speed changed to " + next + "x on Surface");
    }

    private void changePictureOnSurface() {
        String next = "fit".equals(prefs().getString("picture_mode","fill")) ?
                "fill" : "fit";
        PlaybackForegroundService service = PlaybackForegroundService.active();
        if (service != null) service.changePicture(next);
        else prefs().edit().putString("picture_mode",next).apply();
        CarToast.makeText(getCarContext(),
                "Кадр: " + ("fit".equals(next) ? "Целиком" : "Заполнить"),
                CarToast.LENGTH_SHORT).show();
        showControls("Picture mode changed to " + next + " on Surface");
    }

    private void seekOnSurface(long delta) {
        PlaybackForegroundService service = PlaybackForegroundService.active();
        if (servicePlayback && service != null) {
            if (service.skipBy(delta)) {
                showControls("Car skip button " + (delta/1000) + "s");
            }
            return;
        }
        // If Android Auto/AARE opens the car screen before the phone's FGS,
        // playback uses the local fallback MediaPlayer. It MUST have seek too.
        if (player == null || !fallbackPrepared || fallbackUri == null) {
            record("Seek unavailable: fallback not prepared; foreground service=" +
                    (service != null));
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - fallbackLastSkipUptime < 450L) return;
        try {
            long baseline = now - fallbackLastSkipUptime < 1800L &&
                    fallbackLastSkipTarget >= 0 ? fallbackLastSkipTarget :
                    player.getCurrentPosition();
            long duration = player.getDuration();
            long requested = baseline + delta;
            long target = Math.max(0L, duration > 0 ?
                    Math.min(requested,duration) : requested);
            player.seekTo(target, MediaPlayer.SEEK_CLOSEST);
            fallbackLastSkipUptime = now;
            fallbackLastSkipTarget = target;
            prefs().edit()
                    .putLong(PlaybackForegroundService.positionKey(fallbackUri),target)
                    .putLong("last_position_ms",target)
                    .putString("last_position_reason","fallback-user-seek").apply();
            showControls("Fallback skip " + (delta/1000) + "s -> " + target + "ms");
        } catch (RuntimeException e) {
            fail("fallback seek",e);
        }
    }

    @Override public void onSurfaceAvailable(@NonNull SurfaceContainer s) {
        sourceGeneration++;
        releasePlayer(true);
        surface = s.getSurface();
        width = s.getWidth();
        height = s.getHeight();
        prefs().edit().putBoolean("surface_connected", surface != null && surface.isValid())
                .putInt("surface_width", width).putInt("surface_height", height).apply();
        stable.setEmpty();
        visible.setEmpty();
        if (surface == null || !surface.isValid()) {
            record("Surface invalid " + width + "x" + height);
            return;
        }
        record("Surface available " + width + "x" + height + " dpi=" + s.getDpi());
        startSelectedSource();
    }

    private void startSelectedSource() {
        if (closed || surface == null || !surface.isValid()) {
            record("Selection deferred: no usable Surface");
            return;
        }
        int generation = ++sourceGeneration;
        releasePlayer();
        String chosen = prefs().getString("video_uri", null);
        videoMode = chosen != null && !chosen.isEmpty();
        errorMessage = null;
        controlsVisible = false;
        handler.removeCallbacks(hideControls);
        if (!videoMode) {
            record("Waiting for video: Surface untouched (NO Canvas.lockCanvas)");
            invalidate();
            return;
        }
        invalidate();
        PlaybackForegroundService service = PlaybackForegroundService.active();
        if (service != null) {
            servicePlayback = true;
            boolean interrupted = prefs().getBoolean("resume_interrupted", false);
            record("Start video through foreground service; resumePaused=" + interrupted);
            service.play(Uri.parse(chosen), surface, !interrupted);
            return;
        }
        // File picker is visible on the phone while it starts the audio FGS.
        // Allow its onCreate() to run before falling back, without disconnecting USB.
        if (prefs().getBoolean("await_audio_service", false)) {
            record("Audio service pending; awaiting initialization");
            handler.postDelayed(() -> {
                if (closed || generation != sourceGeneration || surface == null || !surface.isValid()) return;
                prefs().edit().putBoolean("await_audio_service", false).apply();
                record("Audio service not ready after 2s; fallback player");
                startSelectedSource();
            }, 2000);
            return;
        }
        servicePlayback = false;
        record("Foreground service unavailable; starting fallback MediaPlayer");
        playFallback(Uri.parse(chosen));
    }

    private void playFallback(Uri uri) {
        String step = "create";
        try {
            MediaPlayer mp = new MediaPlayer();
            player = mp;
            fallbackUri = uri;
            fallbackPrepared = false;
            fallbackLastSkipUptime = -10000L;
            fallbackLastSkipTarget = -1L;
            step = "audio attributes";
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
            step = "setDataSource";
            mp.setDataSource(getCarContext(), uri);
            step = "setSurface";
            mp.setSurface(surface);
            step = "setLooping";
            mp.setLooping(true);
            mp.setOnVideoSizeChangedListener((p, w, h) -> record("Fallback decoded " + w + "x" + h));
            mp.setOnPreparedListener(p -> {
                if (closed || player != p) return;
                try {
                    p.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING);
                    final boolean start = !prefs().getBoolean("resume_interrupted",false);
                    long position = prefs().getLong(
                            PlaybackForegroundService.positionKey(uri),0L);
                    if(position > 0L) {
                        // Seek completion can arrive after Surface destruction.
                        // Guard identity and remove the one-shot callback.
                        p.setOnSeekCompleteListener(ready -> {
                            if (closed || player != ready) return;
                            ready.setOnSeekCompleteListener(null);
                            finishFallbackPreparing(ready,start);
                        });
                        p.seekTo(position,MediaPlayer.SEEK_CLOSEST_SYNC);
                        record("Fallback restore requested at " + position +
                                "ms; autoPlay=" + start);
                    } else {
                        finishFallbackPreparing(p,start);
                    }
                } catch (RuntimeException e) {
                    fail("fallback prepared/restore",e);
                }
            });
            mp.setOnErrorListener((p, what, extra) -> {
                errorMessage = "MediaPlayer async error " + what + "/" + extra;
                record(errorMessage);
                invalidate();
                return true;
            });
            step = "prepareAsync";
            mp.prepareAsync();
            record("Fallback preparing asynchronously");
        } catch (Exception e) {
            fail("fallback setup: " + step, e);
            releasePlayer();
            // No Canvas fallback: painting here reintroduces producer contention.
        }
    }

    private void finishFallbackPreparing(MediaPlayer ready, boolean autoplay) {
        if (closed || ready != player) return;
        fallbackPrepared = true;
        try {
            if(autoplay) {
                ready.start();
                record("Fallback playback STARTED");
            } else {
                record("Fallback restored PAUSED (car interruption priority)");
            }
        } catch (RuntimeException e) {
            fallbackPrepared = false;
            fail("fallback start",e);
        }
    }

    /** Persist the fallback timestamp before its Surface or player goes away. */
    private void storeFallbackPosition(String reason, boolean interrupted) {
        if (player == null || fallbackUri == null) return;
        SharedPreferences.Editor editor = prefs().edit();
        if(fallbackPrepared) {
            try {
                long position = Math.max(0L,player.getCurrentPosition());
                // The immediately returned position can lag a recent async seek.
                // Never overwrite its requested position while it is pending.
                if(fallbackLastSkipTarget >= 0 &&
                        SystemClock.uptimeMillis()-fallbackLastSkipUptime < 1800L)
                    position = fallbackLastSkipTarget;
                editor.putLong(PlaybackForegroundService.positionKey(fallbackUri),position)
                        .putLong("last_position_ms",position)
                        .putString("last_position_reason",reason);
            }catch(RuntimeException e){record("Fallback position unavailable");}
        }
        if(interrupted) editor.putBoolean("resume_interrupted",true);
        editor.apply();
    }

    private void fail(String stage, Throwable exception) {
        errorMessage = stage + ": " + exception.getClass().getSimpleName();
        record("FAILED at " + errorMessage);
        Log.e(TAG, "Failure at " + stage, exception);
        invalidate();
    }

    private void record(String event) {
        Log.i(TAG, event);
        SharedPreferences p = prefs();
        String report = "Last event: " + event + "\nDate: " + new Date()
                + "\nSurface: " + width + "x" + height
                + "\nVisible: " + visible.toShortString()
                + "\nStable: " + stable.toShortString()
                + "\nMode: " + (videoMode ? "video" : "waiting");
        String history = p.getString("screen_events", "") + new Date() + " | " + event + "\n";
        if (history.length() > 6000) history = history.substring(history.length() - 6000);
        p.edit().putString("diagnostics", report).putString("screen_events", history).apply();
    }

    @Override public void onVisibleAreaChanged(@NonNull Rect r) {
        visible.set(r); record("Visible area changed");
    }

    @Override public void onStableAreaChanged(@NonNull Rect r) {
        stable.set(r);
        prefs().edit().putInt("video_safe_left",r.left)
                .putInt("video_safe_top",r.top)
                .putInt("video_safe_right",r.right)
                .putInt("video_safe_bottom",r.bottom).apply();
        PlaybackForegroundService s = PlaybackForegroundService.active();
        if (s != null) s.updateVisibleVideoArea(r.left,r.top,r.right,r.bottom);
        record("Stable area changed");
    }

    @Override public void onClick(float x, float y) {
        if (!videoMode) {
            record("Touch on waiting screen");
            return;
        }
        if (!controlsVisible) {
            // First touch only reveals the host-rendered controls and time.
            // Critically: do not touch MediaPlayer or suspend playback here.
            showControls("First tap: show video controls");
        } else {
            // Second touch of the video (not a host button) toggles pause/play.
            togglePlayback();
            showControls("Second tap: toggle play/pause");
        }
    }

    private void togglePlayback() {
        if (servicePlayback) {
            PlaybackForegroundService svc = PlaybackForegroundService.active();
            if (svc != null) { svc.toggle(); return; }
            record("Play/Pause failed: audio service unavailable"); return;
        }
        if (player == null) { record("Play/Pause: no player"); return; }
        if(!fallbackPrepared) { record("Fallback play/pause: preparing"); return; }
        try {
            if (player.isPlaying()) {
                player.pause();
                storeFallbackPosition("fallback-user-pause",false);
                record("Fallback paused");
            } else {
                player.start();
                prefs().edit().putBoolean("resume_interrupted",false).apply();
                record("Fallback resumed");
            }
        } catch (RuntimeException e) { fail("fallback play/pause", e); }
    }

    @Override public void onSurfaceDestroyed(@NonNull SurfaceContainer s) {
        sourceGeneration++;
        controlsVisible = false;
        handler.removeCallbacks(hideControls);
        PlaybackForegroundService svc = PlaybackForegroundService.active();
        if (servicePlayback && svc != null) {
            svc.suspendForCarUi("Surface destroyed / OEM rear camera");
        }
        releasePlayer(true);
        surface = null;
        prefs().edit().putBoolean("surface_connected", false).apply();
        record("Surface destroyed; playback position retained");
    }

    private void releasePlayer() { releasePlayer(false); }

    private void releasePlayer(boolean carInterrupted) {
        if (servicePlayback) {
            PlaybackForegroundService svc = PlaybackForegroundService.active();
            if (svc != null) svc.stopPlayback();
        }
        servicePlayback = false;
        if (player != null) {
            storeFallbackPosition("fallback-player-release",carInterrupted);
            try { player.release(); } catch (RuntimeException ignored) {}
            player = null;
        }
        fallbackUri = null;
        fallbackPrepared = false;
        fallbackLastSkipTarget = -1L;
        fallbackLastSkipUptime = -10000L;
    }
}
