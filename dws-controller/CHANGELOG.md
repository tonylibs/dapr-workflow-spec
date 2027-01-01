# Changelog

## [2.3.1](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v2.3.0...dws-controller-v2.3.1) (2027-01-01)


### Documentation

* **agents:** package guidance in AGENTS.md, and Docker in code-execution sandboxes ([f1fd8a9](https://github.com/tonylibs/dapr-workflow-spec/commit/f1fd8a931de94437bcd710d8b3442ead390d8797))

## [2.3.0](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v2.2.2...dws-controller-v2.3.0) (2027-01-01)


### Features

* **jq:** refuse calls that bypass the Dapr sidecar ([f5d3d5c](https://github.com/tonylibs/dapr-workflow-spec/commit/f5d3d5cf535fe0e93521dffaf073307022cb3ec2))

## [2.2.2](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v2.2.1...dws-controller-v2.2.2) (2027-01-01)


### Bug Fixes

* **controller:** collect what an unfinished deploy left behind ([da0e7ec](https://github.com/tonylibs/dapr-workflow-spec/commit/da0e7ec1685d4ace2ebda9ba0e42c9354938175e))
* **controller:** do not take Knative revision Deployments for orchestrators ([10c87e4](https://github.com/tonylibs/dapr-workflow-spec/commit/10c87e4097d07c3fedc88fa4ce3fd1c7f6deb7de))

## [2.2.1](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v2.2.0...dws-controller-v2.2.1) (2027-01-01)


### Bug Fixes

* **controller:** refuse a step whose Service another workflow owns ([3e7d1e6](https://github.com/tonylibs/dapr-workflow-spec/commit/3e7d1e6529f19724fd35d877e761dd8927af99b6))

## [2.2.0](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v2.1.1...dws-controller-v2.2.0) (2027-01-01)


### Features

* **controller:** deploy one dws-jq function per expression site ([ef807cd](https://github.com/tonylibs/dapr-workflow-spec/commit/ef807cdf4a98a4600ed4db1ff220706f56143853))
* **controller:** deploy one dws-jq function per expression site ([70ffe45](https://github.com/tonylibs/dapr-workflow-spec/commit/70ffe4570078aac36a6ed34eb0ba532c28d61c0b))
* **controller:** plan dws-jq functions in the v1 compiler behind a switch ([9d465c5](https://github.com/tonylibs/dapr-workflow-spec/commit/9d465c5b6e19557b758b420e49a59b5d0f665fc0))


### Bug Fixes

* **controller:** guard Service ownership and the deadline of jq function deploys ([c269863](https://github.com/tonylibs/dapr-workflow-spec/commit/c2698634a5218e308d63b0f13b3506261e92cfa5))

## [2.1.1](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v2.1.0...dws-controller-v2.1.1) (2026-12-29)


### Bug Fixes

* **controller:** keep Knative user-info annotations when re-applying a step ([4aa7bb6](https://github.com/tonylibs/dapr-workflow-spec/commit/4aa7bb6c57e826b869455b7ac529bf31701e9de6))
* **controller:** keep Knative user-info annotations when re-applying a step ([6b8a6e6](https://github.com/tonylibs/dapr-workflow-spec/commit/6b8a6e69c0817ab579af4741b3c445169f3c02a5)), closes [#182](https://github.com/tonylibs/dapr-workflow-spec/issues/182)

## [2.1.0](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v2.0.0...dws-controller-v2.1.0) (2026-11-30)


### Features

* **controller:** add ExpressionSite model and ClaimedAppIds ([2eb8a3a](https://github.com/tonylibs/dapr-workflow-spec/commit/2eb8a3ac504aabee5d136436c37d0f942a344b91))
* **controller:** implement ExpressionSiteFinder and golden tests ([7503587](https://github.com/tonylibs/dapr-workflow-spec/commit/750358713d763569646ca3a69b1ac0509571b501))
* **controller:** implement jq field rules, lexer, and template rewriter ([688ffc5](https://github.com/tonylibs/dapr-workflow-spec/commit/688ffc5966836549a986f202b94a30f97e93d039))
* **controller:** implement jq secret scanner and variable collector ([eccfcea](https://github.com/tonylibs/dapr-workflow-spec/commit/eccfcea8cf0f262feb7d767da17323d43a3c81f3))
* **controller:** jq expression-site finder (2m.1) ([22dfaee](https://github.com/tonylibs/dapr-workflow-spec/commit/22dfaee75851df1d68acae63902113408ed6594d))


### Bug Fixes

* **controller:** accept every static $secrets spelling dws-jq accepts ([691a2b2](https://github.com/tonylibs/dapr-workflow-spec/commit/691a2b2ddb6c7845d92d3573c2d82e9b306642c6))
* **controller:** give each nested until strategy its own jq site owner ([6c53c03](https://github.com/tonylibs/dapr-workflow-spec/commit/6c53c03a3861de6cb8ec7d695a4f97483cbcd452))
* **controller:** reject a catch.retry / raise.error name missing from use ([5740f4b](https://github.com/tonylibs/dapr-workflow-spec/commit/5740f4be93d386eb7dd6b0c73e44577d21bd1139))
* **controller:** report a refused jq loop variable once, not per site ([1a15979](https://github.com/tonylibs/dapr-workflow-spec/commit/1a15979578f21288cd0506822c16dc0f0b306f4e))
* **controller:** treat a blank data-flow string as an empty jq expression ([46327de](https://github.com/tonylibs/dapr-workflow-spec/commit/46327de3afebeac94051899859fc3ba4a2cde036))
* **controller:** word the jq site app-ID error for sites, not nodes ([63cb662](https://github.com/tonylibs/dapr-workflow-spec/commit/63cb6623357e6db400b3cf2870bf2e62e44434c0))


### Documentation

* **controller:** document compile.jq and record 2m.1 roadmap status ([59073e7](https://github.com/tonylibs/dapr-workflow-spec/commit/59073e7751689f3dcf5c3fabd75a5e4d06d59a66))

## [2.0.0](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v1.5.0...dws-controller-v2.0.0) (2026-11-28)


### ⚠ BREAKING CHANGES

* **runtime:** The v2 compiler now emits wait and listen as leaf Flow definitions with scope-specific fields.

### Features

* **runtime:** classify wait and listen as Flow controllers ([a6405d5](https://github.com/tonylibs/dapr-workflow-spec/commit/a6405d547fc252455137fd1a3f01e05f28b950a7))

## [1.5.0](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v1.4.0...dws-controller-v1.5.0) (2026-11-27)


### Features

* **controller:** assign dedicated service account to steps ([3ee9534](https://github.com/tonylibs/dapr-workflow-spec/commit/3ee9534c5d617262bff268c8d90d25d62a9d9ef6))
* **controller:** isolate per-image pull-secret overrides on dws-task-override ([a5f4292](https://github.com/tonylibs/dapr-workflow-spec/commit/a5f4292e5b123cc6b85420103c694487599db96f))

## [1.4.0](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v1.3.0...dws-controller-v1.4.0) (2026-11-15)


### Features

* **controller:** stamp a trigger ConfigMap for scheduled versions ([7e726f7](https://github.com/tonylibs/dapr-workflow-spec/commit/7e726f746199959feffeb11fd1b4c46dc1c406fb))
* **controller:** validate schedule time triggers at submit ([55e08b1](https://github.com/tonylibs/dapr-workflow-spec/commit/55e08b1605b260942be168349b66e52a9a6f9cda))
* scheduling Phase 6a — time triggers (every/cron/after) via dws-schedule-time ([6046db6](https://github.com/tonylibs/dapr-workflow-spec/commit/6046db6664781aa02e5326730c8c09a038c7674b))


### Bug Fixes

* **controller:** disable the jsii package cache in the runtime image ([8df833a](https://github.com/tonylibs/dapr-workflow-spec/commit/8df833abb66d3b0182e217d78fd70c45287be851))


### Documentation

* **openspec:** complete phase-6a controller tasks, drain is an annotation ([a80f40a](https://github.com/tonylibs/dapr-workflow-spec/commit/a80f40ad9e3816bd038a69d16e7fe6d218b9356b))

## [1.3.0](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v1.2.1...dws-controller-v1.3.0) (2026-11-01)


### Features

* **controller:** add DWS_LOG_FORMAT json logging with scrubber and contract test ([5220cd4](https://github.com/tonylibs/dapr-workflow-spec/commit/5220cd4ab8c6166ae145f515c38327dfa5d9eab0))
* **controller:** stamp DWS_LOG_FORMAT=json on instrumented orchestrators ([474e48f](https://github.com/tonylibs/dapr-workflow-spec/commit/474e48fe0c2204158cfff27263ce3ce288a2cba7))


### Bug Fixes

* **controller:** keep document URL query and userinfo out of OpenAPI fetch errors ([60726b0](https://github.com/tonylibs/dapr-workflow-spec/commit/60726b0cfecb7d07b852f8b63f55d59f1fdc4fe7))


### Documentation

* **openspec:** propose observability-phase4-log-trace-correlation ([1488723](https://github.com/tonylibs/dapr-workflow-spec/commit/14887238840cba7cb9c32a30cfe5feabdba241b5))

## [1.2.1](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v1.2.0...dws-controller-v1.2.1) (2026-10-11)


### Bug Fixes

* **controller:** set daprd metrics port to 9095 on Knative steps ([18b4dae](https://github.com/tonylibs/dapr-workflow-spec/commit/18b4dae9346833ecc02d67e4226a9d376ab63847))

## [1.2.0](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v1.1.1...dws-controller-v1.2.0) (2026-10-11)


### Features

* **controller:** render one merged Dapr Configuration per workload ([85e553c](https://github.com/tonylibs/dapr-workflow-spec/commit/85e553c75d774a4957f8ba95fe5f55e4fbb73e51))

## [1.1.1](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v1.1.0...dws-controller-v1.1.1) (2026-10-10)


### Bug Fixes

* **controller:** grant orchestrator pods dedicated RBAC and config store access ([f5e0b15](https://github.com/tonylibs/dapr-workflow-spec/commit/f5e0b15b09a23975a027204767380fa023ee0a24))

## [1.1.0](https://github.com/tonylibs/dapr-workflow-spec/compare/dws-controller-v1.0.0...dws-controller-v1.1.0) (2026-10-10)


### Features

* **controller:** instrument the compiled orchestrator when observability is on ([8c7f59c](https://github.com/tonylibs/dapr-workflow-spec/commit/8c7f59cb4cd570072a3e949974b9b5b595199627))
* **controller:** refactor code ([2800d43](https://github.com/tonylibs/dapr-workflow-spec/commit/2800d4323f90e8b326b9fed21efc81dbfbcb8a07))


### Bug Fixes

* **controller:** restore single-line WARN and stable orchestrator env order ([82a6675](https://github.com/tonylibs/dapr-workflow-spec/commit/82a6675574fc649cc0ef27159ffecc1521196e94))
