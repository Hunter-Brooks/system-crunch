package com.lwe.backend.scheduler;

import com.lwe.backend.scheduler.SchedulerDtos.Proposal;

/** Source of proposals for queued jobs. Only the deterministic mock exists in M04. */
public interface ProposalProvider {

    String name();

    Proposal propose(Proposal request);
}
