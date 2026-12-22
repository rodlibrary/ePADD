package edu.stanford.epadd.collectionviewer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import edu.stanford.muse.AddressBookManager.AddressBook;
import edu.stanford.muse.AddressBookManager.Contact;
import edu.stanford.muse.LabelManager.Label;
import edu.stanford.muse.LabelManager.LabelManager;
import edu.stanford.muse.datacache.Blob;
import edu.stanford.muse.datacache.BlobStore;
import edu.stanford.muse.ie.variants.EntityBookManager;
import edu.stanford.muse.index.Archive;
import edu.stanford.muse.index.ArchiveReaderWriter;
import edu.stanford.muse.index.Document;
import edu.stanford.muse.index.EmailDocument;
import edu.stanford.muse.ner.model.NEType;
import edu.stanford.muse.util.Span;
import edu.stanford.muse.webapp.ModeConfig;

import javax.mail.Address;
import javax.mail.internet.InternetAddress;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;

/**
 * Exports an ePADD Delivery Module package as JSON lines for CollectionViewer.
 *
 * The Delivery package is ePADD's working format (a serialized session, Lucene
 * indexes and blobs), so it is read here with ePADD's own classes, exactly as
 * the Delivery Module reads it.
 *
 * Usage:
 *   java -cp <epadd classes and libs> edu.stanford.epadd.collectionviewer.DeliveryExport
 *        [--with-attachments] [--include-restricted] [--in-place] PACKAGE_DIR OUTPUT_DIR
 *
 * PACKAGE_DIR is the folder that holds the package's bag (the one containing
 * bagit.txt and data/). By default the package is copied to a temporary folder
 * first, because loading an archive can write to it (for example, to record
 * bag-cleaning warnings); the original is never modified.
 *
 * OUTPUT_DIR receives:
 *   manifest.json          what was read, counts, and the options used
 *   labels.json            every label: id, name, type, restriction details
 *   correspondents.jsonl   one line per address-book contact: names, emails
 *   messages.jsonl         one line per message (see writeMessage)
 *   attachments/           with --with-attachments: files named by SHA-256
 *
 * Messages carrying a restriction label are skipped unless --include-restricted
 * is given. ePADD already leaves them out of the Processing-to-Delivery export;
 * this is a second check, and the count of skipped messages is in the manifest.
 */
public class DeliveryExport {

    public static final String FORMAT_VERSION = "1";

    private final Path packageDir;
    private final Path outputDir;
    private final boolean withAttachments;
    private final boolean includeRestricted;
    private final boolean inPlace;
    private final Gson gson = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    private int messagesWritten = 0;
    private int messagesSkippedRestricted = 0;
    private int messagesFailed = 0;
    private int attachmentsWritten = 0;
    private int attachmentsMissing = 0;
    private final List<String> warnings = new ArrayList<>();

    public DeliveryExport(Path packageDir, Path outputDir, boolean withAttachments, boolean includeRestricted, boolean inPlace) {
        this.packageDir = packageDir;
        this.outputDir = outputDir;
        this.withAttachments = withAttachments;
        this.includeRestricted = includeRestricted;
        this.inPlace = inPlace;
    }

    public static void main(String[] args) {
        boolean withAttachments = false, includeRestricted = false, inPlace = false;
        List<String> paths = new ArrayList<>();
        for (String a : args) {
            switch (a) {
                case "--with-attachments": withAttachments = true; break;
                case "--include-restricted": includeRestricted = true; break;
                case "--in-place": inPlace = true; break;
                case "-h": case "--help": usage(); System.exit(0); break;
                default:
                    if (a.startsWith("--")) { System.err.println("Unknown option: " + a); usage(); System.exit(2); }
                    paths.add(a);
            }
        }
        if (paths.size() != 2) { usage(); System.exit(2); }
        try {
            DeliveryExport ex = new DeliveryExport(Paths.get(paths.get(0)), Paths.get(paths.get(1)), withAttachments, includeRestricted, inPlace);
            ex.run();
            System.out.println("Wrote " + ex.messagesWritten + " messages to " + paths.get(1)
                    + " (" + ex.messagesSkippedRestricted + " restricted skipped, " + ex.messagesFailed + " failed)");
            System.exit(ex.messagesFailed > 0 ? 1 : 0);
        } catch (Exception e) {
            System.err.println("Export failed: " + e);
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static void usage() {
        System.err.println("Usage: DeliveryExport [--with-attachments] [--include-restricted] [--in-place] PACKAGE_DIR OUTPUT_DIR");
    }

    public void run() throws IOException {
        if (!Files.isDirectory(packageDir))
            throw new IOException("Not a folder: " + packageDir);
        Files.createDirectories(outputDir);

        Path workDir = packageDir;
        Path tempDir = null;
        try {
            if (!inPlace) {
                tempDir = Files.createTempDirectory("epadd-delivery-");
                workDir = tempDir.resolve(packageDir.getFileName().toString());
                copyTree(packageDir, workDir);
            }

            ModeConfig.mode = ModeConfig.Mode.DELIVERY;
            Archive archive = ArchiveReaderWriter.readArchiveIfPresent(workDir.toString(), ModeConfig.Mode.DELIVERY);
            if (archive == null)
                throw new IOException("No ePADD archive found in " + packageDir + " (expected bagit.txt and data/sessions/default" + ArchiveReaderWriter.SESSION_SUFFIX + ")");

            try {
                LabelManager labels = archive.getLabelManager();
                writeLabels(labels);
                writeCorrespondents(archive.getAddressBook());
                writeMessages(archive, labels);
                writeManifest(archive);
            } finally {
                archive.close();
            }
        } finally {
            if (tempDir != null) deleteTree(tempDir);
        }
    }

    /* ---------- labels ---------- */

    private void writeLabels(LabelManager lm) throws IOException {
        JsonArray arr = new JsonArray();
        if (lm != null) {
            for (Label l : lm.getAllLabels()) {
                JsonObject o = new JsonObject();
                o.addProperty("id", l.getLabelID());
                o.addProperty("name", l.getLabelName());
                o.addProperty("type", l.getType() == null ? null : l.getType().name());
                o.addProperty("description", l.getDescription());
                o.addProperty("system", l.isSysLabel());
                if (l.getType() == LabelManager.LabType.RESTRICTION) {
                    o.addProperty("restrictionType", l.getRestrictionType() == null ? null : l.getRestrictionType().name());
                    if (l.getRestrictedUntilTime() > 0)
                        o.addProperty("restrictedUntil", Instant.ofEpochMilli(l.getRestrictedUntilTime()).toString());
                    if (l.getRestrictedForYears() > 0)
                        o.addProperty("restrictedForYears", l.getRestrictedForYears());
                    o.addProperty("appliesToMessageText", l.getLabelAppliesToMessageText());
                }
                arr.add(o);
            }
        }
        writeString(outputDir.resolve("labels.json"), gson.toJson(arr));
    }

    /* ---------- correspondents ---------- */

    private void writeCorrespondents(AddressBook ab) throws IOException {
        try (Writer w = writer("correspondents.jsonl")) {
            if (ab == null) return;
            Contact self = ab.getContactForSelf();
            int n = 0;
            for (Contact c : ab.allContacts()) {
                if (c == null) continue;
                int id = ++n;
                JsonObject o = new JsonObject();
                o.addProperty("id", id);
                o.addProperty("name", c.pickBestName());
                o.add("names", toArray(c.getNames()));
                o.add("emails", toArray(c.getEmails()));
                o.addProperty("isOwner", c == self);
                w.write(gson.toJson(o));
                w.write('\n');
            }
        }
    }

    /* ---------- messages ---------- */

    private void writeMessages(Archive archive, LabelManager lm) throws IOException {
        EntityBookManager ebm = null;
        try { ebm = archive.getEntityBookManager(); }
        catch (Exception e) { warnings.add("Entities not available: " + e.getMessage()); }

        BlobStore blobs = archive.getBlobStore();
        Path attachDir = outputDir.resolve("attachments");
        if (withAttachments) Files.createDirectories(attachDir);

        try (Writer w = writer("messages.jsonl")) {
            for (Document d : archive.getAllDocs()) {
                if (!(d instanceof EmailDocument)) continue;
                EmailDocument ed = (EmailDocument) d;
                try {
                    Set<String> labelIds = archive.getLabelIDs(ed);
                    if (labelIds == null) labelIds = Collections.emptySet();
                    if (!includeRestricted && lm != null && labelIds.stream().anyMatch(id -> lm.isRestrictionLabel(id))) {
                        messagesSkippedRestricted++;
                        continue;
                    }
                    w.write(gson.toJson(message(archive, ed, labelIds, ebm, blobs, attachDir)));
                    w.write('\n');
                    messagesWritten++;
                } catch (Exception e) {
                    messagesFailed++;
                    if (warnings.size() < 200)
                        warnings.add("Message " + ed.getUniqueId() + ": " + e);
                }
            }
        }
    }

    /**
     * One message: id, messageId, threadId, date, dateUncertain, folders,
     * from, to, cc, bcc (each {name, email}), subject, body, labels,
     * attachments ({name, contentType, size, sha256, file}) and entities
     * ({text, type}).
     */
    private JsonObject message(Archive archive, EmailDocument ed, Set<String> labelIds, EntityBookManager ebm,
                               BlobStore blobs, Path attachDir) throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("id", ed.getUniqueId());
        o.addProperty("messageId", ed.messageID);
        o.addProperty("threadId", ed.threadID > 0 ? Long.toString(ed.threadID) : null);
        o.addProperty("date", ed.date == null ? null : ed.date.toInstant().toString());
        o.addProperty("dateUncertain", ed.hackyDate);
        Set<String> folders = new LinkedHashSet<>();
        if (ed.folderNames != null) folders.addAll(ed.folderNames);
        if (ed.folderName != null) folders.add(ed.folderName);
        o.add("folders", toArray(folders));
        o.add("from", addresses(ed.from));
        o.add("to", addresses(ed.to));
        o.add("cc", addresses(ed.cc));
        o.add("bcc", addresses(ed.bcc));
        o.addProperty("subject", ed.description);
        o.addProperty("body", archive.getContents(ed, true));
        o.add("labels", toArray(labelIds));

        JsonArray atts = new JsonArray();
        if (ed.attachments != null) {
            for (Blob b : ed.attachments) {
                JsonObject a = new JsonObject();
                a.addProperty("name", b.getFilename());
                a.addProperty("contentType", b.contentType);
                a.addProperty("size", b.getSize());
                byte[] data = null;
                try { data = blobs == null ? null : blobs.getDataBytes(b); }
                catch (IOException e) { /* recorded below */ }
                if (data == null) {
                    attachmentsMissing++;
                    a.addProperty("sha256", (String) null);
                    a.addProperty("file", (String) null);
                } else {
                    String sha = sha256(data);
                    a.addProperty("sha256", sha);
                    if (withAttachments) {
                        String file = sha + extension(b.getFilename());
                        Path p = attachDir.resolve(file);
                        if (!Files.exists(p)) { Files.write(p, data); attachmentsWritten++; }
                        a.addProperty("file", "attachments/" + file);
                    } else a.addProperty("file", (String) null);
                }
                atts.add(a);
            }
        }
        o.add("attachments", atts);

        JsonArray ents = new JsonArray();
        if (ebm != null) {
            try {
                Set<String> seen = new HashSet<>();
                for (Span s : ebm.getEntitiesInDoc(ed, true)) {
                    String type = NEType.getTypeForCode(s.getType()).getDisplayName();
                    if (!seen.add(type + "\u0000" + s.getText())) continue;
                    JsonObject e = new JsonObject();
                    e.addProperty("text", s.getText());
                    e.addProperty("type", type);
                    ents.add(e);
                }
            } catch (Exception e) {
                if (warnings.size() < 200) warnings.add("Entities for " + ed.getUniqueId() + ": " + e.getMessage());
            }
        }
        o.add("entities", ents);
        return o;
    }

    private JsonArray addresses(Address[] list) {
        JsonArray arr = new JsonArray();
        if (list == null) return arr;
        for (Address a : list) {
            if (a == null) continue;
            JsonObject o = new JsonObject();
            if (a instanceof InternetAddress) {
                InternetAddress ia = (InternetAddress) a;
                o.addProperty("name", ia.getPersonal());
                o.addProperty("email", ia.getAddress());
            } else {
                o.addProperty("name", (String) null);
                o.addProperty("email", a.toString());
            }
            arr.add(o);
        }
        return arr;
    }

    /* ---------- manifest ---------- */

    private void writeManifest(Archive archive) throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("format", "collectionviewer-epadd-delivery");
        o.addProperty("formatVersion", FORMAT_VERSION);
        o.addProperty("generatedAt", Instant.now().toString());
        o.addProperty("package", packageDir.toAbsolutePath().toString());
        o.addProperty("epaddVersion", edu.stanford.epadd.Version.version);
        JsonObject opts = new JsonObject();
        opts.addProperty("withAttachments", withAttachments);
        opts.addProperty("includeRestricted", includeRestricted);
        opts.addProperty("inPlace", inPlace);
        o.add("options", opts);
        JsonObject counts = new JsonObject();
        counts.addProperty("documentsInArchive", archive.getAllDocs().size());
        counts.addProperty("messagesWritten", messagesWritten);
        counts.addProperty("messagesSkippedRestricted", messagesSkippedRestricted);
        counts.addProperty("messagesFailed", messagesFailed);
        counts.addProperty("attachmentFilesWritten", attachmentsWritten);
        counts.addProperty("attachmentsMissing", attachmentsMissing);
        o.add("counts", counts);
        o.add("warnings", toArray(warnings));
        writeString(outputDir.resolve("manifest.json"), new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(o));
    }

    /* ---------- helpers ---------- */

    private Writer writer(String name) throws IOException {
        return Files.newBufferedWriter(outputDir.resolve(name), StandardCharsets.UTF_8);
    }

    private static void writeString(Path p, String s) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(p, StandardCharsets.UTF_8)) { w.write(s); w.write('\n'); }
    }

    private static JsonArray toArray(Collection<String> values) {
        JsonArray arr = new JsonArray();
        if (values != null) for (String v : values) if (v != null) arr.add(v);
        return arr;
    }

    static String sha256(byte[] data) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(h.length * 2);
            for (byte x : h) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** ".pdf" from "Report.PDF"; empty when there is no safe extension. */
    static String extension(String filename) {
        if (filename == null) return "";
        int i = filename.lastIndexOf('.');
        if (i < 0 || i == filename.length() - 1) return "";
        String ext = filename.substring(i + 1).toLowerCase(Locale.ROOT);
        return ext.matches("[a-z0-9]{1,8}") ? "." + ext : "";
    }

    private static void copyTree(Path from, Path to) throws IOException {
        Files.walkFileTree(from, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(to.resolve(from.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, to.resolve(from.relativize(file).toString()), StandardCopyOption.COPY_ATTRIBUTES);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void deleteTree(Path root) {
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file); return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path dir, IOException e) throws IOException {
                    Files.delete(dir); return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            System.err.println("Could not remove temporary copy " + root + ": " + e.getMessage());
        }
    }
}
