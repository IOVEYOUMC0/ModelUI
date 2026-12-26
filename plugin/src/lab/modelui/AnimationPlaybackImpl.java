package lab.modelui;

import lab.modelui.api.AnimationInfo;
import lab.modelui.api.AnimationPlayback;
import lab.modelui.api.DisplayAnimation;
import lab.modelui.api.ModelInfo;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;

final class AnimationPlaybackImpl implements AnimationPlayback {
    private final Catalog.Model source;
    private final ModelInfo model;
    private final AnimationInfo animation;
    private final DisplayAnimation state;
    private final World world;
    private final long startedAt;

    AnimationPlaybackImpl(Catalog.Model source, ModelInfo model, DisplayAnimation state, World world) {
        this.source = source;
        this.model = model;
        animation = ApiBridge.animationInfo(source, state.animation());
        this.state = state;
        this.world = world;
        startedAt = world.getGameTime();
    }

    @Override public ModelInfo model() {
        return model;
    }

    @Override public AnimationInfo animation() {
        return animation;
    }

    @Override public DisplayAnimation state() {
        return state;
    }

    @Override public long startedAt() {
        return startedAt;
    }

    private PlaybackMath.State snapshot() {
        return PlaybackMath.at(animation, state, startedAt, world.getGameTime());
    }

    @Override public double elapsedSeconds() {
        return snapshot().elapsedSeconds();
    }

    @Override public double progress() {
        return snapshot().progress();
    }

    @Override public double durationSeconds() {
        return animation.seconds();
    }

    @Override public boolean finished() {
        return snapshot().finished();
    }

    @Override public ItemStack itemStack() {
        return WorldPreview.item(source, ApiBridge.tag(state, startedAt));
    }
}
