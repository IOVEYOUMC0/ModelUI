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

    private final java.util.function.BooleanSupplier valid;

    AnimationPlaybackImpl(Catalog.Model source, ModelInfo model, DisplayAnimation state, World world,
                          java.util.function.BooleanSupplier valid) {
        this(source, model, state, world, valid, world.getGameTime());
    }

    AnimationPlaybackImpl(Catalog.Model source, ModelInfo model, DisplayAnimation state, World world,
                          java.util.function.BooleanSupplier valid, long start) {
        this.valid = valid;
        this.source = source;
        this.model = model;
        animation = ApiBridge.animationInfo(source, state.animation());
        this.state = state;
        this.world = world;
        startedAt = start;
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

    private void check() {
        ExternalDisplays.requireMain();
        if (!valid.getAsBoolean() || org.bukkit.Bukkit.getWorld(world.getUID()) != world)
            throw new IllegalStateException("Playback retired or world unloaded");
    }

    private PlaybackMath.State snapshot() {
        check();
        return PlaybackMath.at(animation, state, startedAt, world.getGameTime());
    }

    @Override public double elapsedSeconds() {
        double elapsed = totalElapsedSeconds();
        return state.speed() == DisplayAnimation.Speed.PAUSED ? elapsed : elapsed % 1200;
    }

    @Override public double totalElapsedSeconds() {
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
        return WorldPreview.item(source, WorldTag.decode(carrier().rgb()));
    }

    @Override public long nextUpdateTick() { return carrier().nextUpdateTick(); }

    @Override public lab.modelui.api.CarrierData carrier() {
        check();
        var wire = PlaybackMath.carrier(animation, state, startedAt, world.getGameTime());
        return new lab.modelui.api.CarrierData(model.itemModel(), wire.tag().encode(), wire.next());
    }
}
