# Start an instance through the controller's daprd (orchestrator app-id = workflow name).
POST {{dapr}}/v1.0/invoke/{{workflow}}/method/workflows/{{workflow}}/instances?instanceId={{instance}}
Content-Type: application/json
file,{{input}};
HTTP *
[Captures]
body: body
