# Then: the controller reports the stack READY with one version and the call step.
GET {{controller}}/workflows/orders
[Options]
retry: 60
retry-interval: 2s
HTTP 200
[Asserts]
jsonpath "$.name" == "orders"
jsonpath "$.version" == "orders@{{versionId}}"
jsonpath "$.status" == "READY"
jsonpath "$.definitionResource" == "dws-def-orders-{{versionId}}"
jsonpath "$.steps" count == 1
jsonpath "$.steps[0]" == "check-inventory"
jsonpath "$.versions" count == 1
jsonpath "$.versions[0].versionId" == "{{versionId}}"
jsonpath "$.versions[0].readyReplicas" == 1
jsonpath "$.versions[0].draining" == false
