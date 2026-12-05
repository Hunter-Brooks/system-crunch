package com.lwe.backend.scheduler;

import com.lwe.backend.scheduler.SchedulerDtos.Proposal;
import java.util.Set;

/**
 * Major-effect rule that pauses a run for approval (ADR 0003 decision 3, ADR 0004 amendment 2026-12-03).
 * A proposal is major when its category is on the approved list, or when any of its effects archives an entity.
 */
final class MajorEffectPolicy {

    private static final String ENTITY_ARCHIVED = "entity_archived";
    private static final Set<String> MAJOR_CATEGORIES = Set.of(
            "new_major_npc_or_faction",
            "major_npc_death",
            "significant_destruction",
            "war",
            "territory_transfer",
            "major_magical_catastrophe",
            "major_political_action_against_pc");

    private MajorEffectPolicy() {
    }

    static boolean isMajor(Proposal proposal) {
        if (MAJOR_CATEGORIES.contains(proposal.category())) {
            return true;
        }
        return proposal.effects() != null
                && proposal.effects().stream().anyMatch(effect -> ENTITY_ARCHIVED.equals(effect.type()));
    }
}
