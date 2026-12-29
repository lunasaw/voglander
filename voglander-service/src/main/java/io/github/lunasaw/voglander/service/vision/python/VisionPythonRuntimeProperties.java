package io.github.lunasaw.voglander.service.vision.python;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Configuration for the same-host worker. The worker receives no host path from a job. */
@ConfigurationProperties(prefix = "voglander.vision-runtime.python")
public class VisionPythonRuntimeProperties {
    private boolean enabled;
    private String transport = "uds";
    private String socket = "";
    private String pythonExecutable = "/usr/bin/python3";
    private String workerScript = "";
    private List<String> workerCommand = List.of();
    private String profile = "py311-cpu";
    private String accelerator = "cpu";
    private String modelPath = "";
    private String pluginId = "lunasaw.yolo-person";
    private String pluginInstanceId = "yolo-person-default";
    private String pluginVersion = "1.0.0";
    private String bundleSha256 = "";
    private String modelAssetId = "yolo26n-pose";
    private String modelAssetSha256 = "";
    /** Absolute local manifest required for MPS. Missing or invalid files make the pin unavailable. */
    private String manifestPath = "";
    private String manifestSha256 = "";
    private Duration workerStartTimeout = Duration.ofSeconds(15);
    private Duration jobTimeout = Duration.ofSeconds(15);
    private int maxConcurrentPerTask = 1;
    private int maxImageBytes = 10 * 1024 * 1024;
    private int maxRestartsPerMinute = 6;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getTransport() { return transport; }
    public void setTransport(String transport) { this.transport = transport; }
    public String getSocket() { return socket; }
    public void setSocket(String socket) { this.socket = socket; }
    public String getPythonExecutable() { return pythonExecutable; }
    public void setPythonExecutable(String pythonExecutable) { this.pythonExecutable = pythonExecutable; }
    public String getWorkerScript() { return workerScript; }
    public void setWorkerScript(String workerScript) { this.workerScript = workerScript; }
    public List<String> getWorkerCommand() { return workerCommand; }
    public void setWorkerCommand(List<String> workerCommand) { this.workerCommand = workerCommand == null ? List.of() : List.copyOf(workerCommand); }
    public String getProfile() { return profile; }
    public void setProfile(String profile) {
        if (profile == null || !("py311-cpu".equals(profile) || "py311-mps-yolo-pose".equals(profile))) {
            throw new IllegalArgumentException("unsupported vision worker profile");
        }
        this.profile = profile;
    }
    public String getAccelerator() { return accelerator; }
    public void setAccelerator(String accelerator) {
        if (!("cpu".equals(accelerator) || "mps".equals(accelerator))) {
            throw new IllegalArgumentException("accelerator must be cpu or mps");
        }
        this.accelerator = accelerator;
    }
    public String getModelPath() { return modelPath; }
    public void setModelPath(String modelPath) { this.modelPath = modelPath == null ? "" : modelPath; }
    public String getPluginId() { return pluginId; }
    public void setPluginId(String pluginId) { this.pluginId = pluginId == null ? "" : pluginId; }
    public String getPluginInstanceId() { return pluginInstanceId; }
    public void setPluginInstanceId(String pluginInstanceId) { this.pluginInstanceId = pluginInstanceId == null ? "" : pluginInstanceId; }
    public String getPluginVersion() { return pluginVersion; }
    public void setPluginVersion(String pluginVersion) { this.pluginVersion = pluginVersion == null ? "" : pluginVersion; }
    public String getBundleSha256() { return bundleSha256; }
    public void setBundleSha256(String bundleSha256) { this.bundleSha256 = bundleSha256 == null ? "" : bundleSha256; }
    public String getModelAssetId() { return modelAssetId; }
    public void setModelAssetId(String modelAssetId) { this.modelAssetId = modelAssetId == null ? "" : modelAssetId; }
    public String getModelAssetSha256() { return modelAssetSha256; }
    public void setModelAssetSha256(String modelAssetSha256) { this.modelAssetSha256 = modelAssetSha256 == null ? "" : modelAssetSha256; }
    public String getManifestPath() { return manifestPath; }
    public void setManifestPath(String manifestPath) { this.manifestPath = manifestPath == null ? "" : manifestPath; }
    public String getManifestSha256() { return manifestSha256; }
    public void setManifestSha256(String manifestSha256) { this.manifestSha256 = manifestSha256 == null ? "" : manifestSha256; }
    public Duration getWorkerStartTimeout() { return workerStartTimeout; }
    public void setWorkerStartTimeout(Duration workerStartTimeout) { this.workerStartTimeout = workerStartTimeout; }
    public Duration getJobTimeout() { return jobTimeout; }
    public void setJobTimeout(Duration jobTimeout) { this.jobTimeout = jobTimeout; }
    public int getMaxConcurrentPerTask() { return maxConcurrentPerTask; }
    public void setMaxConcurrentPerTask(int maxConcurrentPerTask) { this.maxConcurrentPerTask = maxConcurrentPerTask; }
    public int getMaxImageBytes() { return maxImageBytes; }
    public void setMaxImageBytes(int maxImageBytes) { this.maxImageBytes = maxImageBytes; }
    public int getMaxRestartsPerMinute() { return maxRestartsPerMinute; }
    public void setMaxRestartsPerMinute(int maxRestartsPerMinute) {
        if (maxRestartsPerMinute <= 0) throw new IllegalArgumentException("maxRestartsPerMinute must be positive");
        this.maxRestartsPerMinute = maxRestartsPerMinute;
    }
}
