# When: POST the definition. Then: 201, a brand-new version.
# stdout = response body; chainsaw-test.yaml reads versionId from it.
POST {{controller}}/workflows
Content-Type: application/yaml
file,workflow.yaml;
HTTP 201
[Asserts]
jsonpath "$.workflow" == "orders"
jsonpath "$.versionId" matches /^v[0-9a-f]{8}$/
jsonpath "$.version" matches /^orders@v[0-9a-f]{8}$/
jsonpath "$.created" == true
