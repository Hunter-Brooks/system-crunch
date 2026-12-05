package com.lwe.backend.scheduler;

import com.lwe.backend.scheduler.SchedulerDtos.CreateRunRequest;
import com.lwe.backend.scheduler.SchedulerDtos.DecisionRequest;
import com.lwe.backend.scheduler.SchedulerDtos.EnqueueJobRequest;
import com.lwe.backend.scheduler.SchedulerDtos.JobView;
import com.lwe.backend.scheduler.SchedulerDtos.RunControlRequest;
import com.lwe.backend.scheduler.SchedulerDtos.RunView;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Scheduler endpoints under /api/v1/worlds/{worldId} (ADR 0004 API section). */
@RestController
@RequestMapping("/api/v1/worlds/{worldId}")
public class SchedulerController {

    private final RunService runs;
    private final RunDriver driver;
    private final RunProgressStream progress;

    public SchedulerController(RunService runs, RunDriver driver, RunProgressStream progress) {
        this.runs = runs;
        this.driver = driver;
        this.progress = progress;
    }

    @PostMapping("/runs")
    @ResponseStatus(HttpStatus.CREATED)
    public RunView createRun(@PathVariable UUID worldId, @Valid @RequestBody CreateRunRequest req) {
        RunView run = runs.createRun(worldId, req);
        driver.start(worldId, run.id());
        return run;
    }

    @GetMapping("/runs/{runId}")
    public RunView getRun(@PathVariable UUID worldId, @PathVariable UUID runId) {
        return runs.getRun(worldId, runId);
    }

    @GetMapping("/runs/{runId}/progress")
    public SseEmitter progress(@PathVariable UUID worldId, @PathVariable UUID runId,
            @RequestHeader(value = "Last-Event-ID", required = false) Long lastEventId) {
        return progress.open(worldId, runId, lastEventId == null ? 0L : lastEventId);
    }

    @PostMapping("/runs/{runId}/pause")
    public RunView pause(@PathVariable UUID worldId, @PathVariable UUID runId,
            @Valid @RequestBody RunControlRequest req) {
        return runs.pause(worldId, runId, req);
    }

    @PostMapping("/runs/{runId}/resume")
    public RunView resume(@PathVariable UUID worldId, @PathVariable UUID runId,
            @Valid @RequestBody RunControlRequest req) {
        RunView run = runs.resume(worldId, runId, req);
        driver.start(worldId, runId);
        return run;
    }

    @PostMapping("/runs/{runId}/cancel")
    public RunView cancel(@PathVariable UUID worldId, @PathVariable UUID runId,
            @Valid @RequestBody RunControlRequest req) {
        return runs.cancel(worldId, runId, req);
    }

    @PostMapping("/runs/{runId}/decisions")
    public RunView decide(@PathVariable UUID worldId, @PathVariable UUID runId,
            @Valid @RequestBody DecisionRequest req) {
        RunView run = runs.decide(worldId, runId, req);
        driver.start(worldId, runId);
        return run;
    }

    @PostMapping("/jobs")
    @ResponseStatus(HttpStatus.CREATED)
    public JobView enqueue(@PathVariable UUID worldId, @Valid @RequestBody EnqueueJobRequest req) {
        return runs.enqueue(worldId, req);
    }
}
