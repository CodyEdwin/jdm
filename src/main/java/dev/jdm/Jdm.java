package dev.jdm;

import com.fasterxml.jackson.databind.JsonNode;
import dev.jdm.api.ApiServer;
import dev.jdm.core.AppConfig;
import dev.jdm.core.AppPaths;
import dev.jdm.core.JdmInfo;
import dev.jdm.engine.DownloadManager;
import dev.jdm.ui.MainFrame;
import dev.jdm.util.Json;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;

/** Application entry point: launches the desktop UI, or performs a small CLI operation against a running instance. */
public final class Jdm {
    private static final System.Logger LOG = System.getLogger(Jdm.class.getName());

    private Jdm() {}

    public static void main(String[] args) {
        // --home must be applied before AppPaths.defaultPaths() is called anywhere.
        for (int i = 0; i < args.length; i++) {
            if ("--home".equals(args[i]) && i + 1 < args.length) {
                System.setProperty("jdm.home", args[i + 1]);
            }
        }
        String command = null;
        String value = null;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "-h", "--help" -> {
                    printUsage();
                    return;
                }
                case "-V", "--version" -> {
                    System.out.println("JDM " + JdmInfo.VERSION);
                    return;
                }
                case "--home" -> i++; // already handled above
                case "--add" -> {
                    if (command != null) {
                        failUsage("Choose only one command (--add, --list or --headless)");
                    }
                    if (i + 1 >= args.length) {
                        failUsage("--add requires a URL");
                    }
                    command = "add";
                    value = args[++i];
                }
                case "--list" -> {
                    if (command != null) {
                        failUsage("Choose only one command (--add, --list or --headless)");
                    }
                    command = "list";
                }
                case "--headless" -> {
                    if (command != null) {
                        failUsage("Choose only one command (--add, --list or --headless)");
                    }
                    command = "serve";
                }
                default -> failUsage("Unknown option: " + arg);
            }
        }
        if ("serve".equals(command)) {
            System.exit(runHeadless());
        }
        if (command != null) {
            System.exit(runClient(command, value));
        }
        launchGui();
    }

    private static void failUsage(String message) {
        System.err.println("jdm: " + message);
        System.err.println();
        printUsage();
        System.exit(2);
    }

    private static void printUsage() {
        System.out.println("""
                JDM — Java Download Manager %s

                Usage:
                  jdm                    Launch the desktop application
                  jdm --headless         Run only the local API and download engine (no window)
                  jdm --add <url>        Queue a download in the running JDM instance
                  jdm --list             List downloads in the running JDM instance

                Options:
                  --home <dir>           Use a different JDM data directory (default: ~/.jdm)
                  -V, --version          Print the version and exit
                  -h, --help             Show this help and exit

                Browser integration listens on 127.0.0.1 using the port and token stored in
                <home>/config.json. Open Settings → Browser integration in the app to copy
                the pairing code for the Firefox extension.""".formatted(JdmInfo.VERSION));
    }

    private static void launchGui() {
        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("JDM needs a graphical display. Use --help for command-line options.");
            System.exit(1);
        }
        AppPaths paths = AppPaths.defaultPaths();
        AppConfig config;
        try {
            config = AppConfig.loadOrCreate(paths.configFile());
        } catch (IOException e) {
            showFatal("JDM could not read or create its configuration:\n" + paths.configFile() + "\n\n" + e.getMessage());
            return;
        }
        SwingUtilities.invokeLater(() -> {
            try {
                MainFrame.setupLookAndFeel(config.theme);
                DownloadManager manager;
                try {
                    manager = new DownloadManager(paths, config);
                } catch (Exception e) {
                    showFatal("JDM could not open its download database:\n" + paths.dbFile() + "\n\n" + e.getMessage());
                    return;
                }
                ApiServer apiServer = null;
                String apiError = null;
                if (config.apiEnabled) {
                    try {
                        apiServer = new ApiServer(manager, config.apiToken, config.apiPort);
                    } catch (IOException e) {
                        apiError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                        LOG.log(System.Logger.Level.WARNING, "Browser integration could not start on port " + config.apiPort, e);
                    }
                }
                MainFrame frame = new MainFrame(manager, paths, config, apiServer, apiError);
                frame.setVisible(true);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "JDM failed to start", e);
                showFatal("JDM failed to start:\n" + e.getMessage());
            }
        });
    }

    private static void showFatal(String message) {
        if (GraphicsEnvironment.isHeadless()) {
            System.err.println(message);
        } else {
            JOptionPane.showMessageDialog(null, message, "JDM", JOptionPane.ERROR_MESSAGE);
        }
        System.exit(1);
    }

    // ------------------------------------------------------------------ headless server mode

    /** Runs the engine and local API without creating any Swing windows (useful for servers and CI smoke tests). */
    private static int runHeadless() {
        AppPaths paths = AppPaths.defaultPaths();
        AppConfig config;
        try {
            config = AppConfig.loadOrCreate(paths.configFile());
        } catch (IOException e) {
            System.err.println("jdm: could not load " + paths.configFile() + ": " + e.getMessage());
            return 1;
        }
        if (!config.apiEnabled) {
            System.err.println("jdm: the local API is disabled in " + paths.configFile()
                    + ". Enable apiEnabled to use --headless.");
            return 1;
        }
        DownloadManager manager;
        try {
            manager = new DownloadManager(paths, config);
        } catch (Exception e) {
            System.err.println("jdm: could not open the download database: " + e.getMessage());
            return 1;
        }
        ApiServer api;
        try {
            api = new ApiServer(manager, config.apiToken, config.apiPort);
        } catch (IOException e) {
            manager.shutdown();
            System.err.println("jdm: could not start the local API on 127.0.0.1:" + config.apiPort + ": " + e.getMessage());
            return 1;
        }
        java.util.concurrent.CountDownLatch stop = new java.util.concurrent.CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            api.close();
            manager.shutdown();
            stop.countDown();
        }, "jdm-shutdown"));
        System.out.println("JDM " + JdmInfo.VERSION + " headless API listening on " + api.baseUrl());
        System.out.println("Data directory: " + paths.home());
        System.out.flush();
        try {
            stop.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 0;
    }

    // ------------------------------------------------------------------ CLI client against the local API

    private static int runClient(String command, String value) {
        AppPaths paths = AppPaths.defaultPaths();
        AppConfig config;
        try {
            // Read-only: --add/--list must not rewrite the config file owned by the running app.
            config = AppConfig.loadReadOnly(paths.configFile());
        } catch (IOException e) {
            System.err.println("jdm: could not load " + paths.configFile() + ": " + e.getMessage());
            return 1;
        }
        if (!config.apiEnabled) {
            System.err.println("jdm: browser integration / local API is disabled in " + paths.configFile());
            return 1;
        }
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        String base = "http://127.0.0.1:" + config.apiPort + JdmInfo.API_PREFIX;
        try {
            if ("add".equals(command)) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("url", value);
                HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/downloads"))
                        .timeout(Duration.ofSeconds(30))
                        .header("X-JDM-Token", config.apiToken)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(Json.mapper().writeValueAsString(body)))
                        .build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                JsonNode json = parse(response.body());
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    System.out.println("Queued " + json.path("id").asText() + "  " + json.path("status").asText()
                            + "  " + json.path("fileName").asText());
                    return 0;
                }
                System.err.println("jdm: " + errorMessage(json, response.statusCode()));
                return 1;
            }
            if ("list".equals(command)) {
                HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/downloads"))
                        .timeout(Duration.ofSeconds(15))
                        .header("X-JDM-Token", config.apiToken)
                        .GET()
                        .build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                JsonNode json = parse(response.body());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    System.err.println("jdm: " + errorMessage(json, response.statusCode()));
                    return 1;
                }
                if (json.isArray() && json.isEmpty()) {
                    System.out.println("No downloads.");
                    return 0;
                }
                System.out.printf("%-36s  %-11s  %-10s  %s%n", "ID", "STATUS", "SIZE", "NAME");
                for (JsonNode d : json) {
                    System.out.printf("%-36s  %-11s  %-10s  %s%n", d.path("id").asText(), d.path("status").asText(),
                            d.path("size").asLong() >= 0 ? dev.jdm.util.Formats.bytes(d.path("size").asLong()) : "—",
                            d.path("fileName").asText());
                }
                return 0;
            }
        } catch (IOException e) {
            String detail = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            System.err.println("jdm: could not reach the running JDM instance at " + base + " (" + detail
                    + "). Is the desktop app open?");
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("jdm: interrupted");
            return 1;
        }
        return 1;
    }

    private static JsonNode parse(String body) {
        try {
            return Json.mapper().readTree(body == null ? "" : body);
        } catch (Exception e) {
            return Json.mapper().nullNode();
        }
    }

    private static String errorMessage(JsonNode json, int status) {
        String message = json.path("error").asText("");
        return message.isBlank() ? "request failed with HTTP " + status : message + " (HTTP " + status + ")";
    }
}
