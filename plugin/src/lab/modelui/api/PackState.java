package lab.modelui.api;

/** UNMANAGED is the legacy, locally installed startup catalog. WAITING needs an external pack manager. */
public enum PackState { UNMANAGED, WAITING, SENT, DOWNLOADING, DOWNLOADED, LOADED, DECLINED, FAILED }
