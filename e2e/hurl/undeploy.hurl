# Remove a workflow and all its versions. 404 = already gone, which is fine.
#   hurl --variables-file ../../.hurl-vars --variable name=<workflow> ../../hurl/undeploy.hurl
DELETE {{controller}}/workflows/{{name}}
HTTP *
[Asserts]
status toString matches /^(204|404)$/
