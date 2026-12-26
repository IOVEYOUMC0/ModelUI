package lab.modelui.api;

import java.util.Set;

/** Immutable, versioned compiler metadata. Bounds include motion and are relative to the display origin, in blocks. */
public record ModelDetails(String backend, Set<String> capabilities, Bounds bounds,
                           String resourceVersion, String protocol, int tileVersion, java.util.List<Bounds> animationBounds) {
    public ModelDetails { capabilities = Set.copyOf(capabilities); animationBounds = java.util.List.copyOf(animationBounds); }

    public record Bounds(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        public Bounds {
            if (!(minX <= maxX && minY <= maxY && minZ <= maxZ)
                || !Double.isFinite(maxX - minX + (maxY - minY) + (maxZ - minZ)))
                throw new IllegalArgumentException("invalid bounds");
        }
    }
}
