# 后端请求示例

这些 JSON 展示机器接口，`D:/...` 是需要替换的绝对路径。先导入或训练模型，再从 `model-inspect` 返回的 variables 构建完整图层映射。每个任务使用独立输出目录。

```powershell
java -jar build/maxent-backend.jar model-import examples/backend/model-import.json
java -jar build/maxent-backend.jar project examples/backend/projection.json
java -jar build/maxent-backend.jar inputs-prepare examples/backend/inputs-prepare.json
java -jar build/maxent-backend.jar project examples/backend/projection-prepared.json
java -jar build/maxent-backend.jar train examples/backend/training.json
java -jar build/maxent-backend.jar batch examples/backend/batch.json
```

CLI/API 说明见 `docs/backend-api.zh-CN.md`。运行项目内的小数据演示可用 `py scripts/backend_demo.py`；该脚本创建自己的新目录并使用实际仓库夹具，不读取或改写 F 盘研究数据。
