package lab.modelui;

import java.nio.file.Path;
import java.util.List;
import lab.modelui.api.AnimationInfo;
import lab.modelui.api.DisplayAnimation;
import lab.modelui.api.ModelInfo;
import lab.modelui.api.ModelUIService;

/** Exercises the public API's immutable catalog and carrier-tag conversion without a running server. */
public final class ExtensionApiTest {
    private static int checks;

    public static void main(String[] args) {
        Catalog catalog = Catalog.load(Path.of("missing-extension-api-catalog.tsv"), ignored -> { });
        ModelUIService service = new ModelUIServiceImpl(catalog, null, null);
        check(service.apiVersion() == ModelUIService.API_VERSION, "API version");
        check(service.models().size() == catalog.size(), "catalog snapshot");
        check(service.model("COURIER").orElseThrow().itemModel().equals("modelui:courier"), "case-insensitive lookup");
        check(service.model("missing").isEmpty(), "missing model");
        try {
            service.models().add(new ModelInfo("x", "x", "modelui:x", List.of(), 1));
            check(false, "catalog snapshot is mutable");
        } catch (UnsupportedOperationException expected) {
            ++checks;
        }

        ModelInfo named = new ModelInfo("fox", "Fox", "modelui:fox", List.of("idle", "walk"), 2.5);
        check(named.animationIndex("WALK") == 1, "animation name lookup");
        check(named.animationIndex("0") == 0, "animation numeric lookup");
        check(named.animationIndex("2") == -1, "animation numeric range");
        ModelInfo unnamed = new ModelInfo("plain", "Plain", "modelui:plain", List.of(), 1);
        check(unnamed.animationIndex("15") == 15 && unnamed.animationIndex("16") == -1, "long wire table range");
        ModelInfo timed = new ModelInfo("timed", "Timed", "modelui:timed", List.of("idle"), 1,
            List.of(new AnimationInfo(0, "idle", 2, DisplayAnimation.Playback.LOOP)));
        check(timed.animationInfo(0).orElseThrow().timed() && timed.animationInfo(1).isEmpty(), "timing lookup");
        try {
            new ModelInfo("bad", "Bad", "modelui:bad", List.of(), Double.NaN);
            check(false, "accepted NaN height");
        } catch (IllegalArgumentException expected) {
            ++checks;
        }

        WorldTag normal = ApiBridge.tag(DisplayAnimation.standard(4), 1234);
        check(normal.equals(new WorldTag(1234, 4, 0, WorldTag.OWN)), "default carrier tag");
        WorldTag loop = ApiBridge.tag(new DisplayAnimation(3, DisplayAnimation.Speed.QUARTER,
            DisplayAnimation.Playback.LOOP, 0), 24001);
        check(loop.clip() == 3 && loop.speed() == 1 && loop.mode() == WorldTag.LOOP
            && loop.start() == 1 && loop.factor() == .25, "quarter-speed loop tag");
        check(ApiBridge.tag(DisplayAnimation.once(2), 10).mode() == WorldTag.ONCE, "once tag");
        check(ApiBridge.tag(DisplayAnimation.holding(2), 10).mode() == WorldTag.HOLD, "hold tag");
        WorldTag paused = ApiBridge.tag(DisplayAnimation.paused(6, .25), 10);
        check(paused.clip() == 6 && paused.speed() == WorldTag.PAUSED
            && paused.start() == Math.round(.25 * WorldTag.PHASES), "paused phase tag");
        for (DisplayAnimation.Speed speed : DisplayAnimation.Speed.values()) {
            if (speed == DisplayAnimation.Speed.PAUSED) continue;
            WorldTag tag = ApiBridge.tag(new DisplayAnimation(0, speed, DisplayAnimation.Playback.DEFAULT, 0), 0);
            check(tag.factor() == speed.factor(), "speed factor " + speed);
        }

        reject(() -> new DisplayAnimation(16, DisplayAnimation.Speed.NORMAL, DisplayAnimation.Playback.DEFAULT, 0));
        reject(() -> DisplayAnimation.paused(0, -.1));
        reject(() -> new DisplayAnimation(0, DisplayAnimation.Speed.PAUSED, DisplayAnimation.Playback.LOOP, 0));
        reject(() -> new DisplayAnimation(0, DisplayAnimation.Speed.NORMAL, DisplayAnimation.Playback.DEFAULT, .5));
        reject(() -> ApiBridge.animation(catalog.get(0), 16));
        check(WorldPreview.scale(.1f) == .1f && WorldPreview.scale(16) == 16, "scale bounds");
        reject(() -> WorldPreview.scale(0));
        reject(() -> WorldPreview.scale(Float.POSITIVE_INFINITY));

        AnimationInfo two = new AnimationInfo(0, "move", 2, DisplayAnimation.Playback.LOOP);
        PlaybackMath.State half = PlaybackMath.at(two, DisplayAnimation.looping(0), 1_000, 1_020);
        check(half.elapsedSeconds() == 1 && half.progress() == .5 && !half.finished(), "half loop progress");
        PlaybackMath.State wrapped = PlaybackMath.at(two, DisplayAnimation.looping(0), 23_990, 24_010);
        check(wrapped.elapsedSeconds() == 1 && wrapped.progress() == .5, "world clock wrap progress");
        PlaybackMath.State once = PlaybackMath.at(two, DisplayAnimation.once(0), 0, 40);
        check(once.progress() == 0 && once.finished(), "completed ONCE follows shader reset");
        PlaybackMath.State held = PlaybackMath.at(two, DisplayAnimation.holding(0), 0, 60);
        check(held.progress() == 1 && held.finished(), "completed HOLD clamps at last pose");
        PlaybackMath.State doubled = PlaybackMath.at(two, new DisplayAnimation(0,
            DisplayAnimation.Speed.DOUBLE, DisplayAnimation.Playback.LOOP, 0), 0, 10);
        check(doubled.progress() == .5, "speed-scaled progress");
        PlaybackMath.State stationary = PlaybackMath.at(two, DisplayAnimation.paused(0, .25), 0, 10_000);
        check(stationary.progress() == .25 && stationary.elapsedSeconds() == .5 && !stationary.finished(),
            "paused progress");
        AnimationInfo knownOnce = new AnimationInfo(0, "once", 2, DisplayAnimation.Playback.ONCE);
        check(PlaybackMath.at(knownOnce, DisplayAnimation.standard(0), 0, 40).finished(), "compiled default mode");
        check(PlaybackMath.at(new AnimationInfo(0, "old", 0, DisplayAnimation.Playback.DEFAULT),
            DisplayAnimation.standard(0), 0, 20).progress() == 0, "old catalog lacks timing");

        for (long ticks : new long[]{24001, 48001, 24_000L * 90000 + 2}) {
            check(PlaybackMath.at(two, DisplayAnimation.once(0), 0, ticks).finished(), "ONCE stays finished");
            check(PlaybackMath.at(two, DisplayAnimation.holding(0), 0, ticks).progress() == 1, "HOLD stays held");
        }
        for (var speed : DisplayAnimation.Speed.values()) {
            if (speed == DisplayAnimation.Speed.PAUSED) continue;
            var choice = new DisplayAnimation(0, speed, DisplayAnimation.Playback.LOOP, 0);
            var clip = new AnimationInfo(0, "odd", 307200.0 / 73129, DisplayAnimation.Playback.LOOP);
            for (long now : new long[]{23960, 24000, 48002, 24000L * 90001 + 17}) {
                var wire = PlaybackMath.carrier(clip, choice, 0, now);
                double x = Math.floorMod(now - wire.tag().start(), 24000) * speed.factor() / 20 / clip.seconds();
                double diff = x - PlaybackMath.at(clip, choice, 0, now).progress();
                check(Math.abs(diff - Math.rint(diff)) <= .501 * speed.factor() / 20 / clip.seconds(), "phase correction");
                check(wire.next() > now, "correction deadline");
            }
        }
        check(PlaybackMath.carrier(two, DisplayAnimation.holding(0), 0, 40).tag().start() == WorldTag.PHASES, "held endpoint");
        check(PlaybackMath.carrier(two, DisplayAnimation.once(0), 0, 40).tag().speed() == WorldTag.PAUSED, "once pinned");
        var dayLoop = new AnimationInfo(0, "day", 1200, DisplayAnimation.Playback.LOOP);
        var aligned = PlaybackMath.carrier(dayLoop, DisplayAnimation.looping(0), 100, 48100);
        check(aligned.next() == Long.MAX_VALUE && aligned.tag().speed() != WorldTag.PAUSED, "aligned day stays moving");
        var verySlow = new AnimationInfo(0, "long", 2400, DisplayAnimation.Playback.HOLD);
        var sparse = PlaybackMath.carrier(verySlow, DisplayAnimation.standard(0), 0, 24000);
        check(sparse.next() == 24020 && sparse.tag().speed() == WorldTag.PAUSED, "long hold correction");
        check(PlaybackMath.carrier(verySlow, DisplayAnimation.standard(0), 0, 48001).tag().start() == WorldTag.PHASES,
            "long hold pinned after two wraps");
        long before = 48113, elapsed = before - 7;
        double phase = PlaybackMath.at(two, DisplayAnimation.looping(0), 7, before).progress();
        var frozen = DisplayAnimation.paused(0, phase);
        check(PlaybackMath.at(two, frozen, before, before + 99999).progress() == phase, "pause across wraps");
        long destination = 11;
        var rebased = PlaybackMath.at(two, DisplayAnimation.looping(0), destination - elapsed, destination);
        check(rebased.progress() == phase && rebased.elapsedSeconds() == elapsed / 20.0, "resume in younger world");
        ((ModelUIServiceImpl) service).close();
        try { service.models(); check(false, "retired API"); } catch (IllegalStateException expected) { ++checks; }
        System.out.println("Extension API: " + checks + " checks");
    }

    private static void reject(Runnable work) {
        try {
            work.run();
            check(false, "accepted invalid API value");
        } catch (IllegalArgumentException expected) {
            ++checks;
        }
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        ++checks;
    }
}
