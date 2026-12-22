# CollectionViewer export

`edu.stanford.epadd.collectionviewer.DeliveryExport` reads an ePADD **Delivery
Module package** and writes it as JSON lines for
[CollectionViewer](https://github.com/rodlibrary/CollectionViewer), which
imports email from ePADD so that restriction decisions are made once, in ePADD
(see `docs/server-design.md` in that repository).

The package is ePADD's own working format: a serialized session file, Lucene
indexes and attachment blobs. Nothing outside ePADD can read it reliably, so
the export runs inside this fork, using the same classes the Delivery Module
uses (`ArchiveReaderWriter`, `Archive`, `LabelManager`, `AddressBook`,
`EntityBookManager`). It is built from the same code as the ePADD that made the
package (this fork is based on ePADD 11.1.6).

## Running it

Build the fork as usual (`README.build.txt`), then run the class with the
ePADD classes and libraries on the classpath, for example from the unpacked
WAR:

```shell
java -Xmx4g -cp "epadd/WEB-INF/classes:epadd/WEB-INF/lib/*" \
  edu.stanford.epadd.collectionviewer.DeliveryExport \
  [--with-attachments] [--include-restricted] [--in-place] \
  PACKAGE_DIR OUTPUT_DIR
```

| Argument | Meaning |
| --- | --- |
| `PACKAGE_DIR` | The package folder exported from the Processing Module to the Delivery Module: the one holding `bagit.txt` and `data/` |
| `OUTPUT_DIR` | Created if missing; existing files of the same names are replaced |
| `--with-attachments` | Also write attachment files to `OUTPUT_DIR/attachments/`, named by SHA-256 |
| `--include-restricted` | Keep messages that carry a restriction label (staff use only; see below) |
| `--in-place` | Read the package where it is instead of from a temporary copy |

By default the package is **copied to a temporary folder first** and the copy
is removed afterwards, because loading an archive can write to it (for
example, ePADD records bag-cleaning warnings in the session file). The
original package, as preserved in Preservica, is never modified. Use
`--in-place` only on a working copy.

The exit code is 0 when every message was written, 1 when the export failed or
any message could not be read (details in `manifest.json`), and 2 for wrong
arguments.

## Output

| File | Contents |
| --- | --- |
| `manifest.json` | Format name and version, time, package path, ePADD version, options, counts (documents in the archive, messages written, restricted messages skipped, failures, attachments written or missing) and up to 200 warnings |
| `labels.json` | Every label: `id`, `name`, `type` (`RESTRICTION`, `GENERAL`, `PERMISSION`), `description`, `system`, and for restriction labels `restrictionType`, `restrictedUntil`, `restrictedForYears`, `appliesToMessageText` |
| `correspondents.jsonl` | One line per address-book contact: `id`, `name` (ePADD's best name), `names`, `emails`, `isOwner` |
| `messages.jsonl` | One line per message (below) |
| `attachments/` | With `--with-attachments`: one file per distinct attachment, `<sha256>.<ext>` |

Each line of `messages.jsonl`:

```json
{
  "id": "ePADD unique id",
  "messageId": "<Message-ID header>",
  "threadId": "12345",
  "date": "2019-04-10T23:30:00Z",
  "dateUncertain": false,
  "folders": ["Inbox"],
  "from": [{"name": "Grace Okafor", "email": "gokafor@example.edu"}],
  "to": [], "cc": [], "bcc": [],
  "subject": "Community meeting",
  "body": "Original message text, as ePADD indexed it",
  "labels": ["label ids, see labels.json"],
  "attachments": [{"name": "agenda.pdf", "contentType": "application/pdf", "size": 48213,
                   "sha256": "…", "file": "attachments/….pdf"}],
  "entities": [{"text": "Cedar Falls", "type": "Place"}]
}
```

`sha256` lets CollectionViewer match an attachment to its preserved copy and
access copy in Preservica, so `--with-attachments` is needed only where those
are not available.

## Restrictions

ePADD leaves messages with a restriction label out of the
Processing-to-Delivery export. The export checks again: any message that still
carries a restriction label is skipped and counted in
`counts.messagesSkippedRestricted`. `--include-restricted` turns this check
off; output made with it must be handled as restricted material.

## Testing

Not yet run against a real package: the fork's Maven build could not be run
where this was written. Before relying on it:

1. Build the fork and export a small test collection from the Processing
   Module to the Delivery Module.
2. Run the export and compare with the Delivery Module: message count, a few
   messages' headers and bodies, attachments and their sizes, correspondents
   and labels.
3. Confirm the original package is unchanged (compare its manifest checksums
   before and after).
4. Run it on a collection with timed restriction labels and confirm none of
   those messages appear.
