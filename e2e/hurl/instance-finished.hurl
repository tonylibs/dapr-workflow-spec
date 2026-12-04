# Poll the instance until it reaches a terminal status; the body is written by the caller.
GET {{dapr}}/v1.0/invoke/{{workflow}}/method/workflows/instances/{{instance}}
[Options]
retry: 60
retry-interval: 2s
HTTP 200
[Asserts]
jsonpath "$.runtimeStatus" matches /^(COMPLETED|FAILED|TERMINATED)$/
[Captures]
body: body
