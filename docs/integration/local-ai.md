# Zairenkai native AI in the App

The AI tab is owned by Zairenkai App. It maps a question to an intent from the App's own catalog
and then to typed calls in a closed tool registry. There is no GGUF file, no model download or
import, no grammar file, no native AI runner and no remote AI service.

## Pieces and where they live

| Piece | Location | Notes |
|---|---|---|
| Tool registry | `app/src/main/assets/intelligence/tools.json` | Tool ids, argument enums and bounds; parsed and validated when the App starts |
| Intent catalog | `app/src/main/assets/intelligence/intents.json` | Intent ids, goals and clarifications per language, keywords, examples and the registry calls each intent resolves to |
| Intent resolution | `:integration-core` (`ai/`) | Deterministic, in-process text matching; no inference engine and no generated free-form text |
| Device access | existing typed clients | Read-only tools go through Core/zthermal; a system change is a Core dry run that the user must approve |

Neither asset is produced by `integration/scripts/build-components.sh`, and neither
`verify_integration.py` nor the Gradle component check expects a built AI binary or AI licences.
Zairenkai-Intelligence-Engine is not a build dependency of this App.

## A turn

1. **Input.** Text is normalised (NFKC, lower case), split into words and bigrams, and the language
   is chosen from the words present. No text leaves the device.
2. **Intent.** Keywords and examples in `intents.json` select an intent. If the request is
   ambiguous or required arguments cannot be inferred, the App shows the catalog's clarification
   in the same language; it does not guess.
3. **Validation.** Every call in the intent is checked against `tools.json`: the tool must exist
   and every supplied or inferred value must be in that tool's enum. Anything unknown is refused
   with a reason and no action is taken.
4. **Read-only tools.** `core.health`, `core.capabilities` and `fas.status` read through Core;
   `thermal.snapshot` uses the packaged zthermal as the app's uid. Results appear as labelled
   device facts. If a needed device component is unavailable, the App says why.
5. **Changes.** `fas.set_profile` becomes a Core operation with `dry_run`. The approval card shows
   Core's verdict and rules; Approve is enabled only when Core allows the change. Core applies and
   verifies it. The AI never calls `zfasd ctl` directly, and with Core down nothing is applied.

## Availability (`intelligence.analysis`)

| State | When |
|---|---|
| `INITIALIZATION_FAILED` | `tools.json` or `intents.json` is missing, unparseable or fails validation |
| `NATIVE_COMPONENT_UNAVAILABLE` | A device component needed for a tool is not packaged for this ABI |
| `UNSUPPORTED_DEVICE` | The device does not meet a capability's stated requirement |
| `NOT_VERIFIED` (usable) | The assets loaded and the native resolver is available; no on-device validation is claimed |

## Verification

JVM and Robolectric tests cover catalog parsing, text matching, refusal paths, tool calls and the
approval flow on a host. No physical-device inference, performance or safety result is claimed;
on-device behaviour remains unverified.
