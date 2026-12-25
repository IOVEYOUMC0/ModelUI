package lab.modelui;

/**
 * The colour of a model sprite in GUI text which shows a bare model with a clip, a direction and a size chosen by the
 * server. The shader only reads it on a sprite which carries model data.
 */
public record GuiTag(int clip, int yaw, int pitch, int zoom, int speed, boolean spin) {
    public static final int YAWS = 64, OWN_PITCH = 0, FULL_SIZE = 8;
    /** Bits 22 and 23 of every instance tag. Red is therefore 64 to 127. */
    static final int MARK = 1 << 22;

    public GuiTag {
        if (clip < 0 || clip >= WorldTag.CLIPS || yaw < 0 || yaw >= YAWS || pitch < 0 || pitch > 15 || zoom < 0 || zoom > 15 || speed < 0 || speed > WorldTag.PAUSED) {
            throw new IllegalArgumentException("gui tag");
        }
    }

    /** The model as its settings show it, without the card around it. */
    public static GuiTag of(int clip) { return new GuiTag(clip, 0, OWN_PITCH, FULL_SIZE, 0, false); }

    /** Degrees, positive to the model's left. Steps of 5.625. */
    public GuiTag turned(double degrees) { return new GuiTag(clip, Math.floorMod(Math.round(degrees * YAWS / 360), YAWS), pitch, zoom, speed, spin); }

    /** Degrees from above, in steps of 10 from -70 to 70. */
    public GuiTag tilted(double degrees) { return new GuiTag(clip, yaw, Math.clamp(Math.round(degrees / 10), -7, 7) + 8, zoom, speed, spin); }

    /** Factor on the size, from a quarter to 3.36 in steps of a quarter octave. */
    public GuiTag scaled(double factor) { return new GuiTag(clip, yaw, pitch, Math.clamp(Math.round(Math.log(factor) / Math.log(2) * 4), -8, 7) + 8, speed, spin); }

    public static GuiTag decode(int rgb) {
        if ((rgb >> 22 & 3) != 1) throw new IllegalArgumentException("no gui tag");
        return new GuiTag(rgb & 15, rgb >> 4 & 63, rgb >> 10 & 15, rgb >> 14 & 15, rgb >> 18 & 7, (rgb >> 21 & 1) != 0);
    }

    public int encode() { return MARK | clip | yaw << 4 | pitch << 10 | zoom << 14 | speed << 18 | (spin ? 1 << 21 : 0); }
}
