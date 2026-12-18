# Upload via validator conversion: example files

Inputs for uploading XLSX / Archi XML / EA XMI. The tool converts them through the validator's
`/api/converter/upload-conversion`, which runs no SHACL or NKD check and is switched by its own
`conversion.upload.enabled` (the validator's `/convert` error gate stays as configured). The tool then runs the
normal upload pipeline on the returned Turtle and requests the validation report for the stored vocabulary, as
for a Turtle upload.

- `happy/`: the validator's golden fixtures, renamed.
- `unhappy/`: mutations of them, plus files the tool refuses before calling the validator.
- `responses/<file>.json`: what the validator's upload conversion (branch `feat/conversion-refuse-duplicate-names`)
  returned for each file sent to it, recorded with `enable-ontology-violation-download=false` as deployed.
  Re-record them when the converter changes: run the validator and
  `curl -F "file=@<f>;filename=vocabulary.<ext>;type=<part type>" <validator>/api/converter/upload-conversion`,
  with `application/xml` for `.xml/.xmi`.

The tests that replay them are `ValidationConversionClientTest` and `OntologyUploadConversionTest`.

| File | Validator | Tool outcome |
|---|---|---|
| happy/excel-vocabulary.xlsx | 200 | stored, 0 rejected |
| happy/excel-codelists.xlsx | 200 | stored, 0 rejected (číselníky) |
| happy/archi-vocabulary.xml | 200 | stored, 0 rejected |
| happy/ea-codelists.xml | 200 | stored, 0 rejected (EA exported as `.xml`) |
| happy/ea-vocabulary.xmi | 200 | stored, 0 rejected (EA as `.xmi`) |
| unhappy/broken.xlsx (not a zip) | 400 `EXCEL_READ_FAILED` "Soubor není platný sešit Excel" | 400 `UPLOAD_CONVERSION_FAILED` |
| unhappy/excel-missing-sheets.xlsx | 400 `EXCEL_READ_FAILED` "Sešit neobsahuje list „…“" | 400 `UPLOAD_CONVERSION_FAILED` |
| unhappy/excel-no-vocabulary-name.xlsx | 400 `VOCABULARY_NAME_MISSING` (names the sheet and row) | 400 `UPLOAD_CONVERSION_FAILED` |
| unhappy/excel-property-domain-missing-class.xlsx | 400 `EXCEL_READ_FAILED` (names the property and the missing class) | 400 `UPLOAD_CONVERSION_FAILED` |
| unhappy/excel-unknown-class-type.xlsx | 400 `EXCEL_READ_FAILED` (names the class, its type and the allowed types) | 400 `UPLOAD_CONVERSION_FAILED` |
| unhappy/archi-no-vocabulary-name.xml | 400 `VOCABULARY_NAME_MISSING` | 400 `UPLOAD_CONVERSION_FAILED` |
| unhappy/archi-truncated.xml | 400 `FILE_PARSE_FAILED` (line and column where the XML breaks) | 400 `UPLOAD_CONVERSION_FAILED` |
| unhappy/not-a-vocabulary.xml | 415 `UNSUPPORTED_FORMAT` | 400 `UPLOAD_CONVERSION_FAILED` |
| unhappy/empty.xlsx | (not sent) | 400 `UPLOAD_FILE_EMPTY` before any call |
| unhappy/vocabulary.csv | (not sent) | 400 `UPLOAD_RDF_FORMAT_UNSUPPORTED` before any call |
| unhappy/excel-unknown-datatype.xlsx | **200**, datatype silently → `rdfs:Literal` | stored, not reported |
| unhappy/excel-invalid-identifier.xlsx | **200**, identifier silently replaced by a generated IRI | stored |
| unhappy/excel-property-and-relationship-same-name.xlsx | 400 `VOCABULARY_DUPLICATE_CONCEPT_NAMES` (lists the names) | 400 `UPLOAD_CONVERSION_FAILED` |

The two 200s in `unhappy/` are content normalisation by the converter: an unknown datatype becomes
`rdfs:Literal` and an invalid identifier a generated IRI. Neither breaks a tool upload rule, so they are stored,
and the post-upload report does not flag them, by design: it checks the vocabulary as stored. No example was
found where the converter's output is then rejected by the tool; the pipeline would still catch one.
