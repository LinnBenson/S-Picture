package io.todu.spicture;

/** 播放器异步定位期间，保留最后一次选择和用户希望的播放状态。 */
final class SeekController {
    interface Output {
        void pausePlayer();

        void seekFrame(int position);

        void startPlayer();
    }

    private final Output output;
    private boolean playing;
    private boolean dragging;
    private boolean seeking;
    private boolean ended;
    private int pending = -1;
    private int inFlight = -1;

    SeekController(Output output) {
        this.output = output;
    }

    boolean playing() {
        return playing;
    }

    boolean ended() {
        return ended;
    }

    boolean busy() {
        return dragging || seeking;
    }

    void toggle() {
        if (playing) {
            pause();
            return;
        }
        playing = true;
        if (ended) seek(0);
        else if (!busy()) output.startPlayer();
    }

    void pause() {
        playing = false;
        output.pausePlayer();
    }

    void beginDrag() {
        dragging = true;
        pending = -1;
        output.pausePlayer();
    }

    // 拖动时若上次预览还在解码，丢弃中间帧；松手目标始终提交。
    void preview(int position) {
        if (dragging && !seeking) seek(position);
    }

    void endDrag(int position) {
        boolean pausedForDrag = dragging;
        dragging = false;
        seek(position, pausedForDrag);
    }

    void seek(int position) {
        seek(position, dragging);
    }

    private void seek(int position, boolean alreadyPaused) {
        ended = false;
        if (seeking) {
            // 松手位置与正在解码的目标相同时，不再重复定位。
            pending = position == inFlight ? -1 : position;
            return;
        }
        seeking = true;
        inFlight = position;
        // 开始拖动时已暂停，松手时不再重复清空预读和刷新控件。
        if (!alreadyPaused) output.pausePlayer();
        output.seekFrame(position);
    }

    // 同时只发出一个定位请求，旧回调不能触发播放或覆盖新的拖动位置。
    void settled() {
        if (!seeking) return;
        seeking = false;
        inFlight = -1;
        if (dragging) return;
        if (pending >= 0) {
            int next = pending;
            pending = -1;
            seek(next);
        } else if (playing) output.startPlayer();
    }

    void complete() {
        if (busy()) return;
        playing = false;
        ended = true;
    }
}
