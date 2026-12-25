package lab.modelui;

/** The 24-bit animation state carried by custom_model_data.colors[0]. */
public record WorldTag(int start, int clip, int speed, int mode) {
    public static final int DAY = 24000;
    public static final int CLIPS = 16;
    public static final int PHASES = 32767;
    public static final int OWN = 0, LOOP = 1, ONCE = 2, HOLD = 3;
    public static final int PAUSED = 7;
    // The shader holds the same table. The index is stored, never the factor.
    private static final double[] SPEEDS = {1, .25, .5, .75, 1.5, 2, 3, 0};

    public WorldTag {
        if (start < 0 || start > PHASES || (speed != PAUSED && start >= DAY) || clip < 0 || clip >= CLIPS
                || speed < 0 || speed >= SPEEDS.length || mode < 0 || mode > 3) {
            throw new IllegalArgumentException("world tag");
        }
    }

    /** Starts at the first frame at this game time, or stands still on it with the paused speed. */
    public static WorldTag at(long gameTime, int clip, int speed, int mode) {
        return new WorldTag(speed == PAUSED ? 0 : Math.floorMod(gameTime, DAY), clip, speed, mode);
    }

    public static WorldTag paused(double phase, int clip) {
        return new WorldTag((int) Math.round(Math.clamp(phase, 0, 1) * PHASES), clip, PAUSED, OWN);
    }

    public static WorldTag decode(int rgb) {
        return new WorldTag(rgb & 0x7FFF, rgb >> 15 & 15, rgb >> 19 & 7, rgb >> 22 & 3);
    }

    public int encode() { return start | clip << 15 | speed << 19 | mode << 22; }
    public double factor() { return SPEEDS[speed]; }

    /** Index of a speed such as "0.5" or "1.5x", -1 when the table has no such step. */
    static int speed(String raw) {
        if (!raw.matches("[0-9]{0,2}(\\.[0-9]{1,4})?[xX]?") || !raw.matches(".*[0-9].*")) return -1;
        double value = Double.parseDouble(raw.replaceFirst("[xX]$", ""));
        for (int i = 0; i < SPEEDS.length; ++i) if (SPEEDS[i] == value) return i;
        return -1;
    }
}
