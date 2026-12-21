package io.todu.spicture;

import android.media.MediaPlayer;

/** 详情页共用同一套进度和音量控件，播放器负责各自的定位回调。 */
interface VideoControl {
    float displayAspect();
    int getDuration();
    int getCurrentPosition();
    void start();
    void pause();
    void seekTo(int target);
    void onSeek(Runnable done);
    void volume(float value);

    record Local(MediaPlayer player) implements VideoControl {
        public float displayAspect() {
            int height = player.getVideoHeight();
            return height > 0 ? (float) player.getVideoWidth() / height : 0;
        }
        public int getDuration() { return player.getDuration(); }
        public int getCurrentPosition() { return player.getCurrentPosition(); }
        public void start() { player.start(); }
        public void pause() { if (player.isPlaying()) player.pause(); }
        public void seekTo(int target) { player.seekTo(target, MediaPlayer.SEEK_CLOSEST); }
        public void onSeek(Runnable done) {
            player.setOnSeekCompleteListener(done == null ? null : p -> done.run());
        }
        public void volume(float value) { player.setVolume(value, value); }
    }
}
