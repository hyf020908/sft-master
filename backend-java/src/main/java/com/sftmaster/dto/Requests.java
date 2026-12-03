package com.sftmaster.dto;
import jakarta.validation.constraints.*;
import java.util.*;
public final class Requests {
 private Requests(){}
 public record UserCreate(@NotBlank String username,@NotBlank String displayName,@Email String email){}
 public record DatasetCreate(@NotBlank String name,String description){}
 public record ExperimentCreate(@NotBlank String name,String description,@NotBlank String baseModel,@NotNull Long datasetVersionId,
   @NotBlank @Pattern(regexp="LORA|QLORA|FULL") String finetuningType,@NotNull @jakarta.validation.Valid TrainingConfig trainingConfig,String evaluationConfigJson){}
 public record TrainingConfig(@DecimalMin("0.00000001") @DecimalMax("1") double learningRate,@DecimalMin("0.1") double numTrainEpochs,
   @Min(1) int perDeviceTrainBatchSize,@Min(1) int gradientAccumulationSteps,@Min(1) int cutoffLen,
   @Min(1) Integer loraRank,@Min(1) Integer loraAlpha,@DecimalMin("0") @DecimalMax("0.999") Double loraDropout,
   String loraTarget,Integer quantizationBit,boolean gradientCheckpointing,boolean bf16,
   @NotBlank @Pattern(regexp="NONE|ZERO2|ZERO3|ZERO3_OFFLOAD") String distributedStrategy,@Min(0) @Max(10) int maxRetries, String modelRevision, @Min(1) Integer deviceCount){}
 public record DeploymentCreate(@NotBlank String deploymentName,@NotBlank @Pattern(regexp="VLLM|LLAMA_FACTORY|EXTERNAL_OPENAI_COMPATIBLE") String backendType,@NotNull Map<String,Object> config){}
 public record ConversationCreate(@NotNull Long deploymentId,@NotBlank String title,String systemPrompt){}
 public record MessageCreate(@NotBlank String content){}
 public record EvaluationCreate(@NotBlank String name,@NotNull Long baseDeploymentId,@NotNull Long candidateDeploymentId,@NotNull Long datasetVersionId,@NotNull Map<String,Object> config){}
 public record HumanReview(@NotNull @Pattern(regexp="BASE|CANDIDATE|TIE|BOTH_BAD") String preference,@Min(1) @Max(5) Integer score,String comment){}
 public record Callback(@NotBlank String eventId,Map<String,Object> payload){}
}
