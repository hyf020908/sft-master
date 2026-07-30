package com.sftmaster.service;
import com.sftmaster.dto.Requests.TrainingConfig;
import com.sftmaster.exception.BusinessException;
import org.springframework.stereotype.Component;
@Component
public class TrainingConfigValidator {
 public void validate(String type,TrainingConfig c){
   if("QLORA".equals(type) && (c.quantizationBit()==null || (c.quantizationBit()!=4 && c.quantizationBit()!=8)))
     throw new BusinessException("INVALID_TRAINING_CONFIG","QLORA requires quantizationBit 4 or 8");
   if(!"FULL".equals(type) && (c.loraRank()==null || c.loraAlpha()==null || c.loraDropout()==null))
     throw new BusinessException("INVALID_TRAINING_CONFIG","LoRA parameters are required");
 }
}
