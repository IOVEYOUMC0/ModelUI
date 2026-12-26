package lab.modelui;

import lab.modelui.api.AnimationInfo;
import lab.modelui.api.DisplayAnimation;

/** Pure logical clock shared by entity-backed and packet-driven carriers. */
final class PlaybackMath {
    private PlaybackMath() {}

    record State(double elapsedSeconds, double progress, boolean finished) {}

    static State at(AnimationInfo animation, DisplayAnimation state, long startedAt, long gameTime) {
        double duration = animation.seconds();
        if (state.speed() == DisplayAnimation.Speed.PAUSED) {
            double phase = Math.clamp(state.phase(), 0, 1);
            return new State(duration * phase, phase, phase >= 1);
        }
        double elapsed = Math.max(0L, gameTime - startedAt) / 20.0;
        if (duration <= 0) return new State(elapsed, 0, false);
        double x = elapsed * state.speed().factor() / duration;
        DisplayAnimation.Playback mode = state.playback() == DisplayAnimation.Playback.DEFAULT
            ? animation.defaultPlayback() : state.playback();
        if (mode == DisplayAnimation.Playback.DEFAULT) mode = DisplayAnimation.Playback.LOOP;
        return switch (mode) {
            case LOOP, DEFAULT -> new State(elapsed, x - Math.floor(x), false);
            case ONCE -> new State(elapsed, x < 1 ? x : 0, x >= 1);
            case HOLD -> new State(elapsed, Math.clamp(x, 0, 1), x >= 1);
        };
    }

    record Carrier(WorldTag tag, long next) {}

    /** Keep a guard interval before the client's modular age wraps. Always rebase from logical time. */
    static Carrier carrier(AnimationInfo animation, DisplayAnimation choice, long start, long now) {
        var logical = at(animation, choice, start, now);
        var wire = ApiBridge.tag(choice, start);
        if (wire.speed() == WorldTag.PAUSED || animation.seconds() == 0)
            return new Carrier(wire, Long.MAX_VALUE);
        if (logical.finished())
            return new Carrier(WorldTag.paused(logical.progress(), wire.clip()), Long.MAX_VALUE);
        double ticks = animation.seconds() * 20 / wire.factor();
        var mode = choice.playback() == DisplayAnimation.Playback.DEFAULT ? animation.defaultPlayback() : choice.playback();
        boolean once = mode == DisplayAnimation.Playback.ONCE || mode == DisplayAnimation.Playback.HOLD;
        long end = once ? start + (long) Math.ceil(ticks) : Long.MAX_VALUE;
        long age = Math.max(0, now - start);
        if (!once && ticks <= WorldTag.DAY && Math.abs(WorldTag.DAY / ticks - Math.rint(WorldTag.DAY / ticks)) < 1e-9)
            return new Carrier(wire, Long.MAX_VALUE);
        // A clip too long for one wire window cannot be represented continuously. Use sparse phase tags.
        if (ticks >= WorldTag.DAY - 40 && age >= WorldTag.DAY - 40)
            return new Carrier(WorldTag.paused(logical.progress(), wire.clip()), Math.min(end, now + 20));
        long anchor = start;
        if (age >= WorldTag.DAY - 40) anchor = now - Math.round(logical.progress() * ticks);
        return new Carrier(ApiBridge.tag(choice, anchor), Math.min(end, anchor + WorldTag.DAY - 40));
    }
}
