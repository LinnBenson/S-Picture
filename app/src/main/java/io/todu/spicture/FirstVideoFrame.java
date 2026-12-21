package io.todu.spicture;

import android.graphics.SurfaceTexture;
import android.view.TextureView;

/** 保留播放器自己的表面回调，直到第一帧真正提交给纹理后再揭开预览。 */
final class FirstVideoFrame implements TextureView.SurfaceTextureListener {
    private final TextureView view;
    private final TextureView.SurfaceTextureListener delegate;
    private final Viewer viewer;

    FirstVideoFrame(Viewer viewer, TextureView view) {
        this.viewer = viewer;
        this.view = view;
        delegate = view.getSurfaceTextureListener();
        view.setSurfaceTextureListener(this);
    }

    void detach() {
        if (view.getSurfaceTextureListener() == this) view.setSurfaceTextureListener(delegate);
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        if (delegate != null) delegate.onSurfaceTextureAvailable(texture, width, height);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
        if (delegate != null) delegate.onSurfaceTextureSizeChanged(texture, width, height);
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        return delegate == null || delegate.onSurfaceTextureDestroyed(texture);
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {
        if (delegate != null) delegate.onSurfaceTextureUpdated(texture);
        detach();
        view.postOnAnimation(() -> viewer.videoFrame(view));
    }
}
