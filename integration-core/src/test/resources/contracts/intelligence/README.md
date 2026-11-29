# Native Local AI contract fixtures

`tools.json` and `intents.json` are byte copies of the App-owned assets in
`app/src/main/assets/intelligence/`. They are fixtures for the JVM test only; no component script
copies them into the APK from another repository.

The App does not package a language model, a grammar or a native runtime. `NativeIntentResolver`
is trained from the synthetic examples in `intents.json`, and every produced call is checked against
the closed `tools.json` before `AiPlanParser` accepts it.

`cases.json` holds the utterances used by `AiTest` and the App UI tests. Expected outcomes are
asserted in the tests, not encoded in these files, so a fixture cannot authorize a device change.
Writes still become Core dry runs and need the user's explicit approval plus Core's apply/verify.
