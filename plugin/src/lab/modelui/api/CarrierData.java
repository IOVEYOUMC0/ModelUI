package lab.modelui.api;

/** Thread-safe value for virtual item metadata. nextUpdateTick is in the source world's game time. */
public record CarrierData(String itemModel, int rgb, long nextUpdateTick) {}
