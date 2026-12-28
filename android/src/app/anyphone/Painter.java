// android/src/app/anyphone/Painter.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Keeps the newest picture of a screen on the graphics chip and copies it into the encoder when told
 * to, as often as told to. Lives on one thread.
 */
final class Painter {
    private static final int RECORDABLE = 0x3142;
    private static final String PLACE = "attribute vec4 at; attribute vec4 from; uniform mat4 turn; varying vec2 spot;"
            + "void main() { gl_Position = at; spot = (turn * from).xy; }";
    private static final String COLOR = "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float; varying vec2 spot; uniform samplerExternalOES picture;"
            + "void main() { gl_FragColor = texture2D(picture, spot); }";
    private static final FloatBuffer CORNERS = floats(-1, -1, 1, -1, -1, 1, 1, 1), SPOTS = floats(0, 0, 1, 0, 0, 1, 1, 1);

    /** What is drawn here is taken by {@link #takeNewest}. */
    final Surface surface;
    private final SurfaceTexture texture;
    private final EGLDisplay display;
    private final EGLContext context;
    private final EGLSurface target;
    private final float[] turn = new float[16];
    private final int turnAt;
    private int waiting;
    private boolean any, released;

    /** {@code changed} runs on {@code handler} whenever there is a new picture. */
    Painter(Surface encoder, int width, int height, Handler handler, Runnable changed) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2], found = new int[1];
        must(EGL14.eglInitialize(display, version, 0, version, 1), "start");
        EGLConfig[] config = new EGLConfig[1];
        int[] wanted = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, RECORDABLE, 1, EGL14.EGL_NONE};
        must(EGL14.eglChooseConfig(display, wanted, 0, config, 0, 1, found, 0) && found[0] > 0, "config");
        context = EGL14.eglCreateContext(display, config[0], EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        must(!EGL14.EGL_NO_CONTEXT.equals(context), "context");
        target = EGL14.eglCreateWindowSurface(display, config[0], encoder, new int[] {EGL14.EGL_NONE}, 0);
        must(!EGL14.EGL_NO_SURFACE.equals(target), "surface");
        must(EGL14.eglMakeCurrent(display, target, target, context), "current");

        int program = program();
        GLES20.glUseProgram(program);
        turnAt = GLES20.glGetUniformLocation(program, "turn");
        corner(GLES20.glGetAttribLocation(program, "at"), CORNERS);
        corner(GLES20.glGetAttribLocation(program, "from"), SPOTS);
        int[] name = new int[1];
        GLES20.glGenTextures(1, name, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, name[0]);
        for (int way : new int[] {GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER}) {
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, way, GLES20.GL_LINEAR);
        }
        GLES20.glViewport(0, 0, width, height);
        texture = new SurfaceTexture(name[0]);
        texture.setDefaultBufferSize(width, height);
        texture.setOnFrameAvailableListener(t -> {
            waiting++;
            changed.run();
        }, handler);
        surface = new Surface(texture);
    }

    private static FloatBuffer floats(float... v) {
        FloatBuffer b = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(v).position(0);
        return b;
    }

    private static void must(boolean ok, String what) {
        if (!ok) throw new IllegalStateException("graphics " + what + ": " + EGL14.eglGetError());
    }

    private static int program() {
        int p = GLES20.glCreateProgram();
        attach(p, GLES20.GL_VERTEX_SHADER, PLACE);
        attach(p, GLES20.GL_FRAGMENT_SHADER, COLOR);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException(GLES20.glGetProgramInfoLog(p));
        return p;
    }

    private static void attach(int program, int kind, String source) {
        int s = GLES20.glCreateShader(kind);
        GLES20.glShaderSource(s, source);
        GLES20.glCompileShader(s);
        GLES20.glAttachShader(program, s);
        GLES20.glDeleteShader(s);
    }

    private static void corner(int at, FloatBuffer values) {
        GLES20.glEnableVertexAttribArray(at);
        GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 0, values);
    }

    /** At once, even if nothing is painted yet: whoever draws the screen must never wait for us. */
    void takeNewest() {
        any |= waiting > 0;
        for (; waiting > 0; waiting--) texture.updateTexImage();
        texture.getTransformMatrix(turn);
    }

    /** Says whether the encoder got it. */
    boolean paint(long markNs) {
        if (released || !any) return false;
        GLES20.glUniformMatrix4fv(turnAt, 1, false, turn, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        EGLExt.eglPresentationTimeANDROID(display, target, markNs);
        return EGL14.eglSwapBuffers(display, target);
    }

    void release() {
        if (released) return;
        released = true;
        surface.release();
        texture.release();
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(display, target);
        EGL14.eglDestroyContext(display, context);
        EGL14.eglReleaseThread();
    }
}
