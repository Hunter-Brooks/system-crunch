package com.lwe.backend.scheduler;

import com.lwe.backend.scheduler.SchedulerDtos.Proposal;
import org.springframework.stereotype.Component;

/** Deterministic mock provider (ADR 0004 decision 4). Live providers arrive in M06. */
@Component
public class MockProposalProvider implements ProposalProvider {

    public static final String NAME = "mock";

    @Override
    public String name() {
        return NAME;
    }

    /** Returns the request unchanged, so the same request always yields the same proposal. */
    @Override
    public Proposal propose(Proposal request) {
        return request;
    }
}
