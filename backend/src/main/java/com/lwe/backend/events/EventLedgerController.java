package com.lwe.backend.events;

import com.lwe.backend.events.EventDtos.CausalityView;
import com.lwe.backend.events.EventDtos.CreateEventRequest;
import com.lwe.backend.events.EventDtos.CreatedEventView;
import com.lwe.backend.events.EventDtos.EventDetailView;
import com.lwe.backend.events.EventDtos.EventView;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Event ledger endpoints under /api/v1 (ADR 0003 decision 7). There is no PATCH or DELETE for events (M13 owns corrections). */
@RestController
@RequestMapping("/api/v1/worlds/{worldId}/events")
public class EventLedgerController {

    private final EventLedgerService service;

    public EventLedgerController(EventLedgerService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CreatedEventView createEvent(@PathVariable UUID worldId, @Valid @RequestBody CreateEventRequest req) {
        return service.createEvent(worldId, req);
    }

    @GetMapping
    public List<EventView> listEvents(@PathVariable UUID worldId,
            @RequestParam(defaultValue = "0") long afterSequence,
            @RequestParam(defaultValue = "50") int limit) {
        return service.listEvents(worldId, afterSequence, limit);
    }

    @GetMapping("/{eventId}")
    public EventDetailView getEvent(@PathVariable UUID worldId, @PathVariable UUID eventId) {
        return service.getEvent(worldId, eventId);
    }

    @GetMapping("/{eventId}/causality")
    public CausalityView causality(@PathVariable UUID worldId, @PathVariable UUID eventId) {
        return service.causality(worldId, eventId);
    }
}
