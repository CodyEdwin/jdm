package dev.jdm.core;

/** Static application metadata shared by the UI, API and CLI. */
public final class JdmInfo {
    public static final String NAME = "JDM";
    public static final String LONG_NAME = "Java Download Manager";
    public static final String VERSION = "1.0.0";
    public static final String USER_AGENT = "JDM/" + VERSION + " (Java Download Manager)";
    public static final String API_PREFIX = "/api/v1";

    private JdmInfo() {}
}
