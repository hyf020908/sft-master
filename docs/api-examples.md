# API examples

交互式定义见 `/swagger-ui.html`，统一响应为 `success/data/message/timestamp`，错误包含 `errorCode/details`。业务接口携带 `X-User-Id`；Worker 回调携带 `X-Internal-Token`，body 必须有唯一 `eventId`。README 给出了用户、数据集、实验与训练的可复制命令。
