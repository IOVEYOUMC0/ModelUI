package lab.modelui.api;

import java.util.Objects;

/**
 * Animation state encoded into a ModelUI carrier item.
 *
 * <p>The model shader supports a fixed speed table. {@code phase} is a fraction from 0 through 1 and is used only
 * by {@link Speed#PAUSED}; moving playback starts from the world time supplied to the service.
 */
public record DisplayAnimation(int animation, Speed speed, Playback playback, double phase) {
    public enum Speed {
        QUARTER(.25), HALF(.5), THREE_QUARTERS(.75), NORMAL(1),
        ONE_AND_HALF(1.5), DOUBLE(2), TRIPLE(3), PAUSED(0);

        private final double factor;

        Speed(double factor) {
            this.factor = factor;
        }

        public double factor() {
            return factor;
        }
    }

    public enum Playback {
        /** Use the default mode compiled into the selected animation. */
        DEFAULT,
        LOOP,
        ONCE,
        HOLD
    }

    public DisplayAnimation {
        Objects.requireNonNull(speed, "speed");
        Objects.requireNonNull(playback, "playback");
        if (animation < 0 || animation >= 16) {
            throw new IllegalArgumentException("animation must be in 0..15");
        }
        if (!Double.isFinite(phase) || phase < 0 || phase > 1) {
            throw new IllegalArgumentException("phase must be in 0..1");
        }
        if (speed == Speed.PAUSED && playback != Playback.DEFAULT) {
            throw new IllegalArgumentException("paused playback uses Playback.DEFAULT; phase controls its position");
        }
        if (speed != Speed.PAUSED && phase != 0) {
            throw new IllegalArgumentException("phase is only valid when speed is PAUSED");
        }
    }

    /** The selected animation with its compiled default playback mode at normal speed. */
    public static DisplayAnimation standard(int animation) {
        return new DisplayAnimation(animation, Speed.NORMAL, Playback.DEFAULT, 0);
    }

    public static DisplayAnimation looping(int animation) {
        return new DisplayAnimation(animation, Speed.NORMAL, Playback.LOOP, 0);
    }

    public static DisplayAnimation once(int animation) {
        return new DisplayAnimation(animation, Speed.NORMAL, Playback.ONCE, 0);
    }

    public static DisplayAnimation holding(int animation) {
        return new DisplayAnimation(animation, Speed.NORMAL, Playback.HOLD, 0);
    }

    /** A stationary frame at {@code phase}, which is a fraction of the selected animation. */
    public static DisplayAnimation paused(int animation, double phase) {
        return new DisplayAnimation(animation, Speed.PAUSED, Playback.DEFAULT, phase);
    }
}
