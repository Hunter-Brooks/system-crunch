# Persistence specification (draft)
Relational current state + immutable events + snapshots, not pure event sourcing. All mutable records carry revision; all world records world_id; UUID PK; composite FK prevents cross-world links. JSONB only for validated extension payloads. Index world/time, world/status, actor/target, due time/priority/sequence, belief holder and vector retrieval. Transactions commit event, effects, jobs and checkpoint together. Use migration tests and database constraints plus service validation.
Table groups (each must receive explicit columns, nullability, constraints and indexes in migration design before implementation):
- worlds, world_settings, calendars, calendar_months, entities, entity_aliases, entity_tags
- locations, territories, territory_claims, routes, map_assets
- characters, npc_profiles, npc_states, player_profiles, capabilities, population_groups, population_conditions
- factions, faction_memberships, faction_roles, faction_states, cultures, religions, entity_affiliations
- relationships, relationship_history, obligations, personality_traits, values, emotional_states, thought_records
- world_facts, beliefs, belief_evidence, memories, information_transmissions
- goals, plans, plan_steps, action_attempts, resource_types, resource_balances, resource_transactions, trade_routes
- magic_systems, magic_abilities, entity_magic_abilities
- world_events, event_participants, event_causes, event_effects, simulation_runs, scheduled_jobs, simulation_checkpoints
- approval_requests, approval_decisions, protection_rules, narrative_threads, thread_participants, thread_events
- campaign_sessions, session_entries, import_documents, import_proposals, conversations, conversation_messages, conversation_proposals
- world_snapshots, audit_records, world_revisions, ai_provider_configs, ai_requests, ai_responses, prompt_versions, usage_records
Reference DDL covers core identity and scheduling only; remaining migration design is a mandatory task gate, not an implied complete schema.
