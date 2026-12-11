---
id: 0003
title: Upload Excel, Archi and Enterprise Architect files through the validator's converter
status: accepted
date: 2026-12-11
authors: Richard Koubek
tags: [upload, validator, conversion, client-request]
supersedes: -
superseded_by: -
---

# 0003 — Upload Excel, Archi and Enterprise Architect files through the validator's converter

## Summary

The client asked for the tool's vocabulary upload to accept every format the ISMD validator can convert
([ismd-org#152](https://github.com/datagov-cz/ismd-org/issues/152)). The tool now accepts Excel
(`.xlsx`), Archi (`.xml`) and Enterprise Architect (`.xml`, `.xmi`) files on the existing upload endpoint.
It sends the file to the validator. The validator converts it to OFN Turtle on a dedicated path that has
its own switch and runs no validation. The tool then stores the Turtle through the unchanged upload
pipeline. The validation report is made afterwards, as for any upload, on the vocabulary as stored.

**NOTE:** This is a pre-release feature decision made at the client's request, not a fix of a finding.
It is recorded for client scrutiny and as an audit trail of the choices made along the way.

## Context

The client's request, verbatim (ismd-org#152, 2026-12-07):

> Aktuálně ISMD nástroj umožňuje upload slovníku pouze ve formě OFN, tj. json-ld/ttl. Cílovým stavem
> požadavku je umožnit upload i artefaktů, které umí převést ISMD validátor.
>
> Z hlediska front-endu by měla být implementace co nejjednodušší; není-li převod možný kvůli nějaké
> chybě, je tato chyba předána uživateli. Validační report není potřeba ukazovat.

So there are three requirements:

1. Accept what the validator can convert.
2. Keep the front end simple, and show a failed conversion's reason to the user.
3. Show no validation report as part of the conversion.

Before this change, `POST /api/ontology/upload` accepted only Turtle and JSON-LD. The validator already
had a converter (`/api/converter/convert`) for Excel, Archi, EA and SSP-by-IRI. It returns OFN data
together with a SHACL report.

## Investigation

- **Feasibility spike, 2026-12-07.**
  - The validator's own fixtures (7 files, all three formats, including číselníky) were converted with
    `/convert`. The returned Turtle was then run through the real `OntologyUploadServiceImpl`, with
    only PostgreSQL and TDB2 mocked.
  - Every file was stored with 0 rejected concepts. Every stored graph was isomorphic to the converted
    Turtle, so the converter's output passes the tool's upload checks without loss and the exporter
    needs no change.
- **Unhappy inputs, 2026-12-11.** Mutations of the fixtures were sent to the validator and through the
  tool (`src/test/resources/upload-conversion/`).
  - Most failures were refused with a reason, but several Excel faults reached the user only as a
    generic "unexpected error".
  - The validator converted three faults instead of refusing them:
    - an unknown datatype became `rdfs:Literal`;
    - an invalid identifier was replaced by a generated IRI;
    - concepts sharing a name were kept.
- **PR review, 2026-12-11.** `/convert` withholds the converted output (400
  `VALIDATION_REPORT_HAS_ERRORS`) whenever its SHACL report contains an error. The exception is when
  `validation.rules.enable-ontology-violation-download=true`.
  - That setting is `false` in dev, test and production. Even the golden fixtures have 8–14 SHACL
    errors.
  - The first end-to-end check ran the validator with the localhost profile, where the setting is
    `true`, which hid this. On a deployed environment every conversion would have been refused.

## Decision

- **D1. The validator converts; the tool does not re-implement the readers.**
  - The validator is where the Excel, Archi and EA readers live and are maintained.
  - The tool sends the uploaded bytes and nothing else, never a URL. It never forwards `fileUrl`,
    which would make the validator fetch an address (SSRF).
- **D2. Same endpoint, same authentication.**
  - The conversion runs inside `POST /api/ontology/upload`, which requires a logged-in user.
  - The browser never calls the validator. No new tool endpoint exists.
  - The front end changes only the accepted file types and messages, which meets "co nejjednodušší".
- **D3. Convert, store, then report (decided 2026-12-11).** The order is:
  1. The validator returns Turtle.
  2. The tool runs the upload pipeline.
  3. The validation report is requested as for any upload, on the stored vocabulary
     (`UploadValidationRunner`, asynchronous and advisory).

  **Why:** the validator and the tool are different gates. If the validator loosens something that the
  tool then rejects or prunes, a report made before the upload would describe a vocabulary that was
  never stored. This meets "Validační report není potřeba ukazovat" for the conversion itself. The
  report that exists afterwards is the same one every upload gets.
- **D4. A separate validator path for the tool's upload, with its own switch (decided 2026-12-11).**
  - The new path is `POST /api/converter/upload-conversion`. It accepts a `file` only, never a URL, and
    converts Excel, Archi and EA only.
  - It runs no SHACL and no NKD check, and returns the Turtle with the conversion's conformance issues.
  - It is switched by `conversion.upload.enabled` (env `CONVERSION_UPLOAD_ENABLED`, default `true`).
    When it is off, the path answers 503 `UPLOAD_CONVERSION_DISABLED`.
  - The validator's own `/convert` and its error gate (`enable-ontology-violation-download`) stay as
    configured, so the validator's UI behaves as before.
- **D5. A duplicate concept name refuses the whole conversion (decided 2026-12-11).**
  - The validator answers 400 `VOCABULARY_DUPLICATE_CONCEPT_NAMES` and lists every shared name.
  - Names are compared per language, ignoring case and whitespace.
  - The check also covers concepts without an identifier, whose names generated the same IRI; before,
    one of them was dropped silently.
  - It applies to every conversion, SSP-by-IRI included.
- **D6. The failure reason reaches the user.**
  - A validator refusal (4xx, or a 500 with its `CONVERSION_FAILED` code) becomes 400
    `UPLOAD_CONVERSION_FAILED`.
  - The message is „Soubor se nepodařilo převést na slovník dle OFN Slovníky: &lt;the validator's
    reason&gt;“, and the validator's code is in `data.validatorErrorCode`.
  - The validator's Excel, Archi and EA messages were rewritten in Czech. Each names the sheet, row,
    concept or XML line to fix.
- **D7. An outage is not a bad file, and a heavy file is not an outage.**
  - A validator that is down, switched off or broken gives 503 and counts toward the circuit breaker
    shared with `/validate`.
  - A refusal does not count.
  - A conversion read timeout (30 s) gives 422 `UPLOAD_RDF_PARSE_TIMEOUT` and does not count either, so
    one user retrying a large file cannot block validation for everyone.
  - Turtle that the tool cannot parse is reported as the validator's fault (503), not the file's.
- **D8. One time budget.** Conversion and parse share the upload's parse deadline (`rdf.parsing.timeout`,
  60 s), so a converted file takes no longer than a Turtle upload before storage begins.
- **D9. The format is chosen by the file extension**, case-insensitively, the same way in the browser and
  in the backend. EA exports often end in `.xml`; the validator tells Archi from EA by the XML header.

Code: tool `ValidationConversionClient`, `ConvertibleFormat`, `UploadFileReader`, `GlobalExceptionHandler`;
validator `UploadConversionController`, `ConversionInput`, `DuplicateConceptNames`, `OfnDocumentBuilder`,
`ConverterEngine`, `ExcelReader`, `DataValidator`. Workflow diagrams:
[`docs/workflows/upload-via-validator-conversion.html`](../workflows/upload-via-validator-conversion.html).

## Alternatives considered

- **Port the readers into the tool.** Rejected: two copies of the Excel, Archi and EA readers would drift,
  and the validator is the reference implementation of the conversion.
- **Let the browser call the validator and upload the result.** Rejected: more front-end work, against
  the request. It would also expose the internal validator to the browser and split one user action into
  two requests.
- **Use the converter's SHACL report, or show it before the upload.** Rejected (D3): the report would not
  describe what was stored, and the client asked not to show it.
- **Turn `enable-ontology-violation-download` on in the deployed environments.** Rejected: it would also
  change what the validator's own UI lets people download. The infrastructure setting is marked „Keep
  false in production“.
- **Add a parameter to `/convert` that skips validation.** Rejected in favour of D4. A separate path keeps
  the public `/convert` contract unchanged, takes no URL at all, and can be switched off on its own.
- **Keep converting duplicate names and leave them to the report.** Rejected (D5): two concepts with one
  name in one vocabulary is an error the author must resolve, not a warning.

## Verification

- **Tool:** `./mvnw verify` passes, with 4766 tests and the coverage gate met.
  - `ValidationConversionClientTest` replays every recorded validator answer and pins the error mapping,
    the breaker and the timeouts.
  - `OntologyUploadConversionTest` runs the real upload pipeline on the recorded Turtle. It checks that
    the stored graph is isomorphic to it, and that the report is requested on the stored graph.
  - `UploadFileReaderConversionTest` covers routing by extension and the shared deadline.
- **Validator:** `./mvnw verify` passes, with 744 tests and the coverage gate met.
  - `UploadConversionControllerTest` converts a golden file on the new path, without calling validation,
    while `/convert` refuses the same file with `VALIDATION_REPORT_HAS_ERRORS`. Validation is stubbed to
    report an error there, so the test does not depend on which rules are switched on (#265 turned one off).
  - `ConversionRefusalTest` and `DuplicateConceptNamesTest` cover each refusal and message.
- **Live, 2026-12-11.** All 18 example files were sent through the tool to a running validator, with
  `enable-ontology-violation-download=false` as deployed.
  - The 5 happy files were stored with 0 rejected concepts.
  - Every refusal reached the user with its reason.
  - Empty and unsupported files were refused before any validator call.
  - The outcomes are listed in `src/test/resources/upload-conversion/README.md`.

## Consequences & follow-ups

- **Merge order:** the validator first. The tool calls `/api/converter/upload-conversion`, which exists
  only from the validator branch `feat/conversion-refuse-duplicate-names` on.
- **Infrastructure:** nothing is required; the path is on by default. `CONVERSION_UPLOAD_ENABLED=false`
  switches it off per environment.
- **Duplicate names:** SSP-by-IRI conversion of a published vocabulary that has duplicate names is now
  refused too.
- **Still converted silently:** an unknown datatype becomes `rdfs:Literal`, and an invalid identifier is
  replaced by a generated IRI. Both are stored; the post-upload report is where the user sees them.
- **Not stored:** the original source file is not kept, only the resulting vocabulary.
- **Open:** a UI smoke test on a deployed environment, and a run with real client exports. The fixtures
  are clean by design.

## References

- Client request: [ismd-org#152](https://github.com/datagov-cz/ismd-org/issues/152)
- Workflow: [`docs/workflows/upload-via-validator-conversion.html`](../workflows/upload-via-validator-conversion.html)
- Example files and outcomes: `src/test/resources/upload-conversion/README.md`
- Branches: tool backend and frontend `feat/upload-via-validator-conversion`, validator
  `feat/conversion-refuse-duplicate-names`
