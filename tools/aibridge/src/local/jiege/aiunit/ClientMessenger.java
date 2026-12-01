package local.jiege.aiunit;

import com.oplus.aiunit.core.FramePackage;
import com.oplus.aiunit.core.callback.IAIMessenger;

/**
 * The client messenger the cloud_fill_light plugin answers through.
 *
 * <p>The plugin's FillLightEngine takes the client messenger out of the frame it is given
 * ("package:client_messenger"), and only hands over the filled photo that way: after the download
 * it puts the jpeg under "imgUrl" in a fresh FramePackage and sends it here. Without this the plugin
 * logs "sendCallbackMessage messenger == null" and the photo never comes back, which is the whole
 * reason nothing but the first "success" reply ever reached the camera.
 *
 * <p>This class is compiled against placeholders and loaded inside the camera process next to the
 * real AIUnit SDK, the same way CloudDetector and CloudConnector are.
 */
public final class ClientMessenger extends IAIMessenger.Stub {
    /** The filled photo, as the plugin downloaded it. */
    public static volatile byte[] image;
    /** The gainmap, when the request asked for one; usually null. */
    public static volatile byte[] gainmap;
    /** When the photo arrived, so a stale one is never mistaken for the current answer. */
    public static volatile long imageAt;
    /** How many frames the plugin has sent; only useful in the log. */
    public static volatile int frames;

    @Override
    public int send(FramePackage frame) {
        if (frame == null) return -1;
        frames++;
        try {
            byte[] photo = frame.removeShareMemory("imgUrl");
            if (photo != null && photo.length > 0) {
                image = photo;
                imageAt = System.currentTimeMillis();
            }
        } catch (Throwable ignored) {
            // the frame simply had no photo in it
        }
        try {
            byte[] map = frame.removeShareMemory("gainmapUrl");
            if (map != null && map.length > 0) gainmap = map;
        } catch (Throwable ignored) {
            // no gainmap, the usual case
        }
        return 0;
    }
}
