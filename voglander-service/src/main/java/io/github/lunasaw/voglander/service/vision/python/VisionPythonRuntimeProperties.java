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
