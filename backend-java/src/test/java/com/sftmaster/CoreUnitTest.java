package com.sftmaster;
import com.sftmaster.config.InternalTokenInterceptor;
import com.sftmaster.dto.Requests.TrainingConfig;
import com.sftmaster.enums.TrainingStatus;
import com.sftmaster.exception.BusinessException;
import com.sftmaster.service.TrainingConfigValidator;
import com.sftmaster.service.DeploymentConfigValidator;
import com.sftmaster.task.TaskMessageFactory;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class CoreUnitTest {
 @Test void stateTransitionsAreGuarded(){assertTrue(TrainingStatus.QUEUED.canTransitionTo(TrainingStatus.VALIDATING));assertFalse(TrainingStatus.QUEUED.canTransitionTo(TrainingStatus.SUCCEEDED));}
 @Test void taskMessageFieldsMatchWorker(){var m=new TaskMessageFactory().create(1,"TRAIN",2,"{}");assertEquals("1",m.get("taskId"));assertEquals("TRAIN",m.get("taskType"));assertNotNull(m.get("createdAt"));}
 @Test void qloraRequiresQuantization(){var c=new TrainingConfig(.001,1,1,1,128,8,16,.1,"all",null,true,false,"NONE",1,null,null);assertThrows(BusinessException.class,()->new TrainingConfigValidator().validate("QLORA",c));}
 @Test void internalTokenIsChecked(){var interceptor=new InternalTokenInterceptor("secret");HttpServletRequest r=mock(HttpServletRequest.class);when(r.getHeader("X-Internal-Token")).thenReturn("bad");assertThrows(BusinessException.class,()->interceptor.preHandle(r,null,null));}
 @Test void deploymentConfigurationRequiresRealEndpoint(){var validator=new DeploymentConfigValidator();assertDoesNotThrow(()->validator.validate("EXTERNAL_OPENAI_COMPATIBLE",java.util.Map.of("baseUrl","https://models.example/v1","modelName","qwen")));assertThrows(BusinessException.class,()->validator.validate("VLLM",java.util.Map.of("baseUrl","http://localhost:8001/v1","servedModelName","qwen")));}
}
