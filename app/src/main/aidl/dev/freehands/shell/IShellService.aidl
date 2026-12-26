package dev.freehands.shell;

import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.view.Surface;
import android.view.SurfaceControl;

/**
 * The whole surface of the shell-uid helper. It has no "run this command"
 * call on purpose: every entry is one bounded operation, and the helper
 * answers only the Freehands app's own uid.
 */
interface IShellService {
    int uid() = 1;
    /** Permission name -> whether the shell user holds it on this device. */
    Bundle diagnose() = 2;

    /** A new virtual display, or -1. */
    int createDisplay(int width, int height, int dpi) = 10;
    void releaseDisplay(int displayId) = 11;
    /** {width, height} in the display's current rotation, or null. */
    int[] displaySize(int displayId) = 12;

    /** Opens a launchable package on a display. Empty on success, else why not. */
    String launch(String packageName, int displayId) = 20;
    boolean forceStop(String packageName) = 21;
    /** A web link, a mail draft or a picture of the media store, in the user's own app for it. */
    String view(String url, String mimeType, int displayId, String packageName) = 22;
    /** Freehands' own browser on a display. */
    String browser(int displayId) = 23;

    /**
     * A ticket for the input of one line. cancel() voids every ticket handed
     * out before it, so input that was still on its way when the user
     * pressed Stop is refused, not only the gesture already playing.
     */
    int ticket() = 29;
    boolean press(int ticket, int displayId, float x, float y, int durationMs) = 30;
    boolean swipe(int ticket, int displayId, float x1, float y1, float x2, float y2, int durationMs) = 31;
    boolean pinch(int ticket, int displayId, float x, float y, float fromSpan, float toSpan, int durationMs) = 32;
    boolean key(int ticket, int displayId, int keyCode) = 33;
    boolean text(int ticket, int displayId, String text) = 34;
    boolean drag(int ticket, int displayId, float x1, float y1, float x2, float y2, int durationMs) = 35;

    Bitmap capture(int displayId, int maxEdge) = 40;
    /** Shows a display on the app's surface until endStream, or until the app is gone. One at a time. */
    boolean stream(int displayId, int width, int height, in Surface target) = 42;
    void endStream() = 43;
    /** The app's own surface stays on the screen, and out of screenshots and mirrors. */
    void keepOutOfCaptures(in SurfaceControl surface) = 44;

    /** MediaCommand on a playing app; an empty package means the latest one. Returns what plays now. */
    Bundle media(String command, String packageName, long positionMs) = 41;

    /** One item of ShellGrant. Empty on success, else why not. */
    String grant(String name) = 50;

    /** What the apps offer to be called directly, as the system lists it; not JSON where it cannot. Too long for one reply, so to be read. */
    ParcelFileDescriptor functions() = 70;
    /** One of those. `ok`, and what it returned or why not in `text`. */
    Bundle call(int ticket, String packageName, String functionId, String parameters) = 71;

    /** Ends the gesture in flight and voids every ticket. */
    void cancel() = 60;
    void shutdown() = 61;
}
