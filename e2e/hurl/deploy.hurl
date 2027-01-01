# POST a definition file (relative to --file-root, i.e. the case folder). No asserts:
# lib/record.sh saves status + body and a Then step checks them.
POST {{controller}}/workflows
Content-Type: application/yaml
file,{{definition}};
HTTP *
[Captures]
body: body
