# Poll GET /workflows/{name} until the stack is READY with the expected version and step.
GET {{controller}}/workflows/{{workflow}}
[Options]
retry: 60
retry-interval: 2s
HTTP 200
[Asserts]
jsonpath "$.name" == "{{workflow}}"
jsonpath "$.status" == "READY"
jsonpath "$.version" == "{{workflow}}@{{versionId}}"
jsonpath "$.definitionResource" == "dws-def-{{workflow}}-{{versionId}}"
jsonpath "$.steps" includes "{{step}}"
jsonpath "$.versions" count == 1
jsonpath "$.versions[0].versionId" == "{{versionId}}"
jsonpath "$.versions[0].readyReplicas" == 1
jsonpath "$.versions[0].draining" == false
