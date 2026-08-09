# API examples

交互式定义见 `/swagger-ui.html`，统一响应为 `success/data/message/timestamp`，错误包含 `errorCode/details`。业务接口携带 `X-User-Id`；创建训练 Run 还必须携带 `Idempotency-Key`。Worker 回调携带 `X-Internal-Token`，body 必须有唯一 `eventId`。README 给出了数据、训练、真实部署和密钥环境变量配置。
