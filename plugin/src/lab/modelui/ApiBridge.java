package lab.modelui;

import lab.modelui.api.DisplayAnimation;
import lab.modelui.api.AnimationInfo;
import lab.modelui.api.ModelInfo;

/** Conversion between the public API value types and ModelUI's packed carrier protocol. */
final class ApiBridge {
    private ApiBridge() {}

    static ModelInfo info(Catalog.Model model) {
        java.util.List<AnimationInfo> timing = java.util.stream.IntStream.range(0, model.clips().size())
            .mapToObj(index -> animationInfo(model, index)).toList();
        return new ModelInfo(model.id(), model.name(), model.itemModel().asString(), model.clips(), model.blocks(), timing);
    }

    static AnimationInfo animationInfo(Catalog.Model model, int animation) {
        String name = animation < model.clips().size() ? model.clips().get(animation) : "";
        Catalog.Motion motion = animation < model.motions().size()
            ? model.motions().get(animation) : new Catalog.Motion(0, "");
        DisplayAnimation.Playback mode = switch (motion.mode()) {
            case "loop" -> DisplayAnimation.Playback.LOOP;
            case "once" -> DisplayAnimation.Playback.ONCE;
            case "hold" -> DisplayAnimation.Playback.HOLD;
            default -> DisplayAnimation.Playback.DEFAULT;
        };
        return new AnimationInfo(animation, name, motion.seconds(), mode);
    }

    static int animation(Catalog.Model model, int animation) {
        int available = model.clips().isEmpty() ? WorldTag.CLIPS : model.clips().size();
        if (animation < 0 || animation >= available) {
            throw new IllegalArgumentException("model " + model.id() + " has animation indexes 0.." + (available - 1));
        }
        return animation;
    }

    static WorldTag tag(DisplayAnimation state, long gameTime) {
        int speed = switch (state.speed()) {
            case NORMAL -> 0;
            case QUARTER -> 1;
            case HALF -> 2;
            case THREE_QUARTERS -> 3;
            case ONE_AND_HALF -> 4;
            case DOUBLE -> 5;
            case TRIPLE -> 6;
            case PAUSED -> WorldTag.PAUSED;
        };
        if (state.speed() == DisplayAnimation.Speed.PAUSED) {
            return WorldTag.paused(state.phase(), state.animation());
        }
        int mode = switch (state.playback()) {
            case DEFAULT -> WorldTag.OWN;
            case LOOP -> WorldTag.LOOP;
            case ONCE -> WorldTag.ONCE;
            case HOLD -> WorldTag.HOLD;
        };
        return WorldTag.at(gameTime, state.animation(), speed, mode);
    }
}
