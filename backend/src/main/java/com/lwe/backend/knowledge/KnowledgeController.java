package com.lwe.backend.knowledge;

import com.lwe.backend.knowledge.KnowledgeDtos.BeliefView;
import com.lwe.backend.knowledge.KnowledgeDtos.CreateFactRequest;
import com.lwe.backend.knowledge.KnowledgeDtos.CreateTransmissionRequest;
import com.lwe.backend.knowledge.KnowledgeDtos.DeliveryResultView;
import com.lwe.backend.knowledge.KnowledgeDtos.FactView;
import com.lwe.backend.knowledge.KnowledgeDtos.MaintenanceResultView;
import com.lwe.backend.knowledge.KnowledgeDtos.MemoryView;
import com.lwe.backend.knowledge.KnowledgeDtos.RelationshipHistoryView;
import com.lwe.backend.knowledge.KnowledgeDtos.RelationshipRequest;
import com.lwe.backend.knowledge.KnowledgeDtos.RelationshipView;
import com.lwe.backend.knowledge.KnowledgeDtos.ThroughMinuteRequest;
import com.lwe.backend.knowledge.KnowledgeDtos.TransmissionView;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * M05 knowledge endpoints under /api/v1/worlds/{worldId} (ADR 0005 decisions 11-12).
 * Delivery and maintenance are explicit caller-triggered operations, not scheduler jobs. Reads do not check caller
 * identity until M08 (ADR 0005 decision 17).
 */
@RestController
@RequestMapping("/api/v1/worlds/{worldId}")
public class KnowledgeController {

    private final KnowledgeService service;

    public KnowledgeController(KnowledgeService service) {
        this.service = service;
    }

    @PostMapping("/facts")
    @ResponseStatus(HttpStatus.CREATED)
    public FactView createFact(@PathVariable UUID worldId, @Valid @RequestBody CreateFactRequest req) {
        return service.createFact(worldId, req);
    }

    @PostMapping("/transmissions")
    @ResponseStatus(HttpStatus.CREATED)
    public TransmissionView createTransmission(@PathVariable UUID worldId,
            @Valid @RequestBody CreateTransmissionRequest req) {
        return service.createTransmission(worldId, req);
    }

    @GetMapping("/transmissions/{transmissionId}")
    public TransmissionView getTransmission(@PathVariable UUID worldId, @PathVariable UUID transmissionId) {
        return service.getTransmission(worldId, transmissionId);
    }

    @PostMapping("/knowledge/deliveries")
    public DeliveryResultView deliver(@PathVariable UUID worldId, @Valid @RequestBody ThroughMinuteRequest req) {
        return service.deliver(worldId, req.throughMinute());
    }

    @PostMapping("/knowledge/maintenance")
    public MaintenanceResultView maintain(@PathVariable UUID worldId, @Valid @RequestBody ThroughMinuteRequest req) {
        return service.maintain(worldId, req.throughMinute());
    }

    @GetMapping("/characters/{entityId}/beliefs")
    public List<BeliefView> beliefs(@PathVariable UUID worldId, @PathVariable UUID entityId) {
        return service.listBeliefs(worldId, entityId);
    }

    @GetMapping("/characters/{entityId}/memories")
    public List<MemoryView> memories(@PathVariable UUID worldId, @PathVariable UUID entityId,
            @RequestParam(defaultValue = "50") int limit) {
        return service.listMemories(worldId, entityId, limit);
    }

    /** 201 when the relationship is created (revision 1), 200 when it is updated. Stale revisions return 409. */
    @PutMapping("/relationships/{sourceEntityId}/{targetEntityId}")
    public ResponseEntity<RelationshipView> putRelationship(@PathVariable UUID worldId,
            @PathVariable UUID sourceEntityId, @PathVariable UUID targetEntityId,
            @Valid @RequestBody RelationshipRequest req) {
        RelationshipView view = service.putRelationship(worldId, sourceEntityId, targetEntityId, req);
        HttpStatus status = view.revision() == 1L ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(view);
    }

    @GetMapping("/relationships")
    public List<RelationshipView> relationships(@PathVariable UUID worldId,
            @RequestParam UUID sourceEntityId) {
        return service.listRelationships(worldId, sourceEntityId);
    }

    @GetMapping("/relationships/{sourceEntityId}/{targetEntityId}")
    public RelationshipView relationship(@PathVariable UUID worldId, @PathVariable UUID sourceEntityId,
            @PathVariable UUID targetEntityId) {
        return service.getRelationship(worldId, sourceEntityId, targetEntityId);
    }

    @GetMapping("/relationships/{sourceEntityId}/{targetEntityId}/history")
    public List<RelationshipHistoryView> relationshipHistory(@PathVariable UUID worldId,
            @PathVariable UUID sourceEntityId, @PathVariable UUID targetEntityId) {
        return service.relationshipHistory(worldId, sourceEntityId, targetEntityId);
    }
}
