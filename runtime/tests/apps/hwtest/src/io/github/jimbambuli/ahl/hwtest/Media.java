package io.github.jimbambuli.ahl.hwtest;

import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.*;
import android.os.SystemClock;
import android.view.KeyEvent;

/** MediaSession, a controller of it, media keys. */
final class Media {
    static MediaSession s;
    static void state(int st, long pos) {
        s.setPlaybackState(new PlaybackState.Builder().setState(st, pos, 1f).setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SEEK_TO).build());
    }
    static void start(Main m) {
        s = new MediaSession(m, "hwtest");
        s.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { Main.log("media onPlay"); state(PlaybackState.STATE_PLAYING, 5000); }
            @Override public void onPause() { Main.log("media onPause"); state(PlaybackState.STATE_PAUSED, 6000); }
            @Override public void onSkipToNext() { Main.log("media onSkipToNext"); }
            @Override public void onSeekTo(long p) { Main.log("media onSeekTo " + p); state(PlaybackState.STATE_PAUSED, p); }
            @Override public void onStop() { Main.log("media onStop"); s.setActive(false); }
        });
        Bitmap b = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        b.eraseColor(0xff00ff00);
        s.setMetadata(new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, "Titel ä").putString(MediaMetadata.METADATA_KEY_ARTIST, "Künstlerin")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, 90000).putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, b).build());
        state(PlaybackState.STATE_PAUSED, 1000);
        s.setActive(true);
        MediaController c = new MediaController(m, s.getSessionToken());
        c.registerCallback(new MediaController.Callback() {
            @Override public void onPlaybackStateChanged(PlaybackState p) { Main.log("media controller state " + p.getState() + " position " + p.getPosition()); }
        });
        Main.log("media controller title " + c.getMetadata().getString(MediaMetadata.METADATA_KEY_TITLE) + " state " + c.getPlaybackState().getState() + " volume " + c.getPlaybackInfo().getMaxVolume());
        m.h.postDelayed(() -> {
            AudioManager am = m.getSystemService(AudioManager.class);
            long t = SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT, 0));
            am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_NEXT, 0));
        }, 500);
    }
}
