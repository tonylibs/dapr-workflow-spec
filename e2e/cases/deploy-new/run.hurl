# Smoke: one instance runs end to end through the orchestrator and the call-http step.
# Instances are started and polled through the controller's daprd (app-id "orders").

# Clear this case's requests from the WireMock journal so re-runs count from zero.
POST {{wiremock}}/__admin/requests/remove
{ "method": "POST", "url": "/deploy-new/inventory" }
HTTP 200

# Start.
POST {{dapr}}/v1.0/invoke/orders/method/workflows/orders/instances?instanceId={{instance}}
Content-Type: application/json
file,input.json;
HTTP 202

# Poll until COMPLETED (up to ~2 min); output = the stub's body (call: http default output).
GET {{dapr}}/v1.0/invoke/orders/method/workflows/instances/{{instance}}
[Options]
retry: 60
retry-interval: 2s
HTTP 200
[Asserts]
jsonpath "$.instanceId" == "{{instance}}"
jsonpath "$.runtimeStatus" == "COMPLETED"
jsonpath "$.output.orderId" == "o-1001"
jsonpath "$.output.inStock" == true
jsonpath "$.output.reserved" == 2

# The step really called the external service, once, with the `set` task's data.
POST {{wiremock}}/__admin/requests/count
{ "method": "POST", "url": "/deploy-new/inventory" }
HTTP 200
[Asserts]
jsonpath "$.count" == 1
