# System module catalog fixture

`catalog.json` was regenerated from the central `module-v0.3.5` release ZIP and the matching
Modules source commit `ac8954ef1570061183c7f77780827c369e5fc86b`, using
`integration/scripts/module_asset.py`. The ZIP SHA-256 is
`8a7366d25119dda41b78cfd0cf0b7e5610f984e9512fc68045339e478fb442c0` (verified against the
`artifact-manifest.json` published with the release). This keeps the fixture's source commit
aligned with `integration/repository-lock.json` and tests the actual released archive metadata.

The central matrix builder creates future App fixtures from its exact source snapshot; it does not
modify this recorded release fixture.
