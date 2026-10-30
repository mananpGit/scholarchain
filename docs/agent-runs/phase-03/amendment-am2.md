# Prompt given to factory-engineer for amendment am-2
Use the factory-engineer agent for an amendment round. I, the human architect, ratify these changes to authority matrix am-1 and record them as am-2. Change nothing else. Do not commit.                          
  1. MatchDecision. The record, the MatchOutcome enum, the decision ID and the codec live in modules/core and are owned by domain-engineer; they are a shared contract. Hadoop, Spark, storage, rag and              
  entity-resolution all use core's type and codec. Fix every place that says otherwise, including any statement that spark reads decisions through entity-resolution's codecs. entity-resolution-engineer owns the   
  match policy, features and feature names, thresholds, calibration, how decisions are produced, and the LLM adjudication JSON schema, in modules/entity-resolution, and must not define a second decision record.   
  Change control: if entity-resolution-engineer needs a field or outcome changed, it reports BLOCKED-ON domain-engineer; domain-engineer changes core with a schema-version bump and updated golden files; consumers 
  are then updated. Fix CLAUDE.md, docs/agents.md, and the domain-engineer and entity-resolution-engineer agent files. Quote each sentence you change.                                                               
  2. The dataset manifest path is datasets/dataset-manifest.yaml (the course specification's name). Fix every reference to datasets/manifest.yaml in docs/agents.md, .claude/commands/run-pipeline.md,               
  .claude/hooks/validate-agents.sh and the hadoop-engineer and dataset-engineer agent files.                                                                                                                         
     Show the full diff for every changed file, run the agent-file validator with --all and show its full output, and report the privilege delta per agent as widened, narrowed or unchanged. Stop for ratification. 
