package com.sftmaster.enums;
import java.util.*;
public enum TrainingStatus {
  CREATED,QUEUED,VALIDATING,PREPARING,RUNNING,EVALUATING,REGISTERING,SUCCEEDED,FAILED,CANCEL_REQUESTED,CANCELED,INTERRUPTED;
  private static final Map<TrainingStatus,Set<TrainingStatus>> ALLOWED=Map.ofEntries(
    Map.entry(CREATED,Set.of(QUEUED)), Map.entry(QUEUED,Set.of(VALIDATING,CANCEL_REQUESTED,FAILED)),
    Map.entry(VALIDATING,Set.of(PREPARING,FAILED,CANCEL_REQUESTED)), Map.entry(PREPARING,Set.of(RUNNING,FAILED,CANCEL_REQUESTED)),
    Map.entry(RUNNING,Set.of(EVALUATING,REGISTERING,FAILED,CANCEL_REQUESTED,INTERRUPTED)),
    Map.entry(EVALUATING,Set.of(REGISTERING,FAILED,CANCEL_REQUESTED)), Map.entry(REGISTERING,Set.of(SUCCEEDED,FAILED)),
    Map.entry(CANCEL_REQUESTED,Set.of(CANCELED,FAILED)), Map.entry(INTERRUPTED,Set.of(QUEUED,FAILED))
  );
  public boolean canTransitionTo(TrainingStatus next){return ALLOWED.getOrDefault(this,Set.of()).contains(next);}
}
