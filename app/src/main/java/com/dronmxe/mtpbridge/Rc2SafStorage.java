package com.dronmxe.mtpbridge;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Acceso nativo Android 11+ (SAF / DocumentsContract) a la carpeta protegida:
 *   Android/data/dji.go.v5/files/waypoint
 * Permite leer todas las ranuras reales de DJI Fly, sobreescribir <GUID>/<GUID>.kmz
 * y actualizar la miniatura en map_preview/<GUID>/<GUID>.jpg directamente dentro del DJI RC 2.
 */
public class Rc2SafStorage {

    private static final String TAG = "Rc2SafStorage";
    public static final String PREFS_NAME = "rc2_saf_prefs";
    public static final String KEY_WAYPOINT_TREE_URI = "dji_waypoint_tree_uri";
    public static final String INITIAL_DJI_WAYPOINT_DOC_URI =
            "content://com.android.externalstorage.documents/document/primary%3AAndroid%2Fdata%2Fdji.go.v5%2Ffiles%2Fwaypoint";

    private static class DocEntry {
        String docId;
        String name;
        String mimeType;
        long size;
        long lastModified;

        boolean isDirectory() {
            return DocumentsContract.Document.MIME_TYPE_DIR.equals(mimeType);
        }
    }

    public static Uri getSavedTreeUri(Context context) {
        try {
            String raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_WAYPOINT_TREE_URI, null);
            if (raw != null && !raw.isEmpty()) {
                return Uri.parse(raw);
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static void saveTreeUri(Context context, Uri treeUri) {
        if (treeUri == null) return;
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_WAYPOINT_TREE_URI, treeUri.toString())
                .apply();
    }

    private static List<DocEntry> listChildren(ContentResolver cr, Uri treeUri, String parentDocId) {
        List<DocEntry> list = new ArrayList<>();
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        String[] projection = new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };
        try (Cursor c = cr.query(childrenUri, projection, null, null, null)) {
            if (c != null) {
                while (c.moveToNext()) {
                    DocEntry e = new DocEntry();
                    e.docId = c.getString(0);
                    e.name = c.getString(1);
                    e.mimeType = c.getString(2);
                    e.size = c.isNull(3) ? 0L : c.getLong(3);
                    e.lastModified = c.isNull(4) ? 0L : c.getLong(4);
                    if (e.name != null) list.add(e);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error listando hijos SAF en " + parentDocId + ": " + e.getMessage());
        }
        return list;
    }

    private static byte[] readDocBytes(ContentResolver cr, Uri treeUri, String docId, int maxBytes) {
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
        try (InputStream is = cr.openInputStream(docUri);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            if (is == null) return null;
            byte[] buf = new byte[8192];
            int r;
            int total = 0;
            while ((r = is.read(buf)) != -1) {
                baos.write(buf, 0, r);
                total += r;
                if (total > maxBytes) break;
            }
            return baos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private static String findChildDir(ContentResolver cr, Uri treeUri, String parentDocId, String name) {
        for (DocEntry e : listChildren(cr, treeUri, parentDocId)) {
            if (e.isDirectory() && e.name.equalsIgnoreCase(name)) {
                return e.docId;
            }
        }
        return null;
    }

    /**
     * Resuelve el docId exacto de la carpeta 'waypoint' aunque el usuario haya
     * autorizado una carpeta padre (ej. 'files', 'dji.go.v5', 'data' o raíz).
     */
    private static String resolveWaypointRootDocId(ContentResolver cr, Uri treeUri) {
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        if (rootDocId == null) return null;
        String lowerId = rootDocId.toLowerCase();
        if (lowerId.endsWith("/waypoint") || lowerId.endsWith(":waypoint")) {
            return rootDocId;
        }
        String[][] subPaths = new String[][]{
                {"waypoint"},
                {"files", "waypoint"},
                {"dji.go.v5", "files", "waypoint"},
                {"data", "dji.go.v5", "files", "waypoint"},
                {"Android", "data", "dji.go.v5", "files", "waypoint"}
        };
        for (String[] sp : subPaths) {
            String cur = rootDocId;
            boolean matched = true;
            for (String seg : sp) {
                cur = findChildDir(cr, treeUri, cur, seg);
                if (cur == null) {
                    matched = false;
                    break;
                }
            }
            if (matched && cur != null) return cur;
        }
        return rootDocId;
    }

    public static List<MtpHelper.DeviceSlotInfo> scanWaypointTree(Context context, Uri treeUri) {
        List<MtpHelper.DeviceSlotInfo> slots = new ArrayList<>();
        if (context == null || treeUri == null) return slots;
        try {
            ContentResolver cr = context.getContentResolver();
            String rootDocId = resolveWaypointRootDocId(cr, treeUri);
            if (rootDocId == null) return slots;
            List<DocEntry> rootChildren = listChildren(cr, treeUri, rootDocId);

            Set<String> seenGuids = new HashSet<>();
            for (DocEntry item : rootChildren) {
                String name = item.name.trim();
                if (name.startsWith(".")) continue;
                String lower = name.toLowerCase();
                if (lower.equals("map_preview") || lower.equals("image") || lower.equals("cache")
                        || lower.equals("kmztemp") || lower.equals("capability")
                        || lower.startsWith("pure_dji_") || lower.startsWith("rc2_dl_") || lower.startsWith("dump_")) {
                    continue;
                }

                DocEntry kmzEntry = null;
                String guid = name;

                if (item.isDirectory()) {
                    List<DocEntry> subFiles = listChildren(cr, treeUri, item.docId);
                    for (DocEntry sf : subFiles) {
                        if (!sf.isDirectory() && sf.name.toLowerCase().endsWith(".kmz")) {
                            kmzEntry = sf;
                            if (sf.name.equalsIgnoreCase(name + ".kmz")) break;
                        }
                    }
                } else if (lower.endsWith(".kmz")) {
                    kmzEntry = item;
                    guid = name.substring(0, name.length() - 4);
                }

                if (kmzEntry == null) continue;
                String normGuid = guid.toLowerCase();
                if (seenGuids.contains(normGuid)) continue;
                seenGuids.add(normGuid);

                MtpHelper.DeviceSlotInfo slot = new MtpHelper.DeviceSlotInfo();
                slot.guid = guid;
                slot.displayName = guid;
                slot.dateModified = kmzEntry.lastModified > 0 ? kmzEntry.lastModified : item.lastModified;
                slot.size = kmzEntry.size;

                byte[] data = readDocBytes(cr, treeUri, kmzEntry.docId, 5_000_000);
                if (data != null && data.length > 0) {
                    MtpHelper.KmzParsedInfo pi = Rc2StorageManager.parseKmzBytes(data);
                    if (pi != null) {
                        if (pi.missionName != null && !pi.missionName.trim().isEmpty()
                                && !pi.missionName.equalsIgnoreCase("Document")) {
                            slot.displayName = pi.missionName.trim();
                        }
                        slot.wpCount = pi.wpCount;
                        slot.coords = pi.coords;
                    }
                }
                slots.add(slot);
            }
            Collections.sort(slots, (a, b) -> Long.compare(b.dateModified, a.dateModified));
        } catch (Exception e) {
            Log.e(TAG, "Error escaneando árbol SAF: " + e.getMessage());
        }
        return slots;
    }

    private static String findOrCreateSubdir(ContentResolver cr, Uri treeUri, String parentDocId, String dirName) throws Exception {
        for (DocEntry e : listChildren(cr, treeUri, parentDocId)) {
            if (e.isDirectory() && e.name.equalsIgnoreCase(dirName)) {
                return e.docId;
            }
        }
        Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId);
        Uri created = DocumentsContract.createDocument(cr, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, dirName);
        return created != null ? DocumentsContract.getDocumentId(created) : null;
    }

    private static boolean writeFileToSafDir(ContentResolver cr, Uri treeUri, String dirDocId, String fileName, String mimeType, File sourceFile) {
        try {
            // 1. Si ya existe el archivo (o un .jpg en map_preview/<GUID>/), sobreescribir EN EL LUGAR ("wt")
            //    Esto evita que Android 11 cree archivos con doble extensión (.jpg.jpg) o sufijos (1).
            boolean isJpg = fileName.toLowerCase().endsWith(".jpg");
            boolean overwroteAny = false;
            for (DocEntry e : listChildren(cr, treeUri, dirDocId)) {
                if (!e.isDirectory() && (e.name.equalsIgnoreCase(fileName) || (isJpg && e.name.toLowerCase().endsWith(".jpg")))) {
                    Uri existingUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, e.docId);
                    try (InputStream in = new FileInputStream(sourceFile);
                         OutputStream out = cr.openOutputStream(existingUri, "wt")) {
                        if (out != null) {
                            byte[] buf = new byte[8192];
                            int len;
                            while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                            out.flush();
                            overwroteAny = true;
                        }
                    } catch (Exception ignored) {}
                }
            }
            if (overwroteAny) return true;

            // 2. Si no existía previamente, crear nuevo archivo usando application/octet-stream para preservar la extensión exacta
            Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, dirDocId);
            String createMime = isJpg ? "application/octet-stream" : mimeType;
            Uri newDocUri = DocumentsContract.createDocument(cr, parentUri, createMime, fileName);
            if (newDocUri == null) return false;

            try (InputStream in = new FileInputStream(sourceFile);
                 OutputStream out = cr.openOutputStream(newDocUri, "wt")) {
                if (out == null) return false;
                byte[] buf = new byte[8192];
                int len;
                while ((len = in.read(buf)) > 0) {
                    out.write(buf, 0, len);
                }
                out.flush();
                return true;
            }
        } catch (Exception e) {
            Log.e(TAG, "Error escribiendo " + fileName + " en SAF: " + e.getMessage());
            return false;
        }
    }

    public static boolean overwriteSlotInTree(Context context, Uri treeUri, String slotGuid, File sourceFile, File cacheDir) {
        if (context == null || treeUri == null || slotGuid == null || sourceFile == null || !sourceFile.exists()) {
            return false;
        }
        String cleanGuid = slotGuid.trim();
        if (cleanGuid.toLowerCase().endsWith(".kmz")) {
            cleanGuid = cleanGuid.substring(0, cleanGuid.length() - 4);
        }

        File tempPure = null;
        File tempPreview = null;
        try {
            ContentResolver cr = context.getContentResolver();
            String rootDocId = resolveWaypointRootDocId(cr, treeUri);
            if (rootDocId == null) return false;

            String missionTitle = Rc2StorageManager.extractMissionTitleFromFile(sourceFile);
            File workCache = (cacheDir != null && cacheDir.exists()) ? cacheDir : context.getCacheDir();
            tempPure = WpmlKmzBuilder.buildPureDjiKmz(sourceFile, workCache, missionTitle);
            File fileToWrite = (tempPure != null && tempPure.exists()) ? tempPure : sourceFile;

            // 1. Localizar o crear carpeta <GUID> y sobreescribir <GUID>.kmz (sin tocar image/ShotSnap.json)
            String slotDirId = findOrCreateSubdir(cr, treeUri, rootDocId, cleanGuid);
            if (slotDirId == null) return false;

            boolean kmzOk = writeFileToSafDir(cr, treeUri, slotDirId, cleanGuid + ".kmz", "application/octet-stream", fileToWrite);
            if (!kmzOk) return false;

            // 2. Generar y actualizar miniatura real en waypoint/map_preview/<GUID>/<GUID>.jpg
            try {
                List<WpmlKmzBuilder.Waypoint> wps = WpmlKmzBuilder.extractWaypoints(fileToWrite);
                tempPreview = new File(workCache, cleanGuid + "_saf_preview.jpg");
                File gen = Rc2PreviewGenerator.generateMissionPreviewJpg(tempPreview, missionTitle, wps);
                if (gen != null && gen.exists()) {
                    String mapPreviewId = findOrCreateSubdir(cr, treeUri, rootDocId, "map_preview");
                    if (mapPreviewId != null) {
                        String guidPreviewId = findOrCreateSubdir(cr, treeUri, mapPreviewId, cleanGuid);
                        if (guidPreviewId != null) {
                            writeFileToSafDir(cr, treeUri, guidPreviewId, cleanGuid + ".jpg", "image/jpeg", gen);
                        }
                    }
                }
            } catch (Exception ignored) {}

            return true;
        } catch (Exception e) {
            Log.e(TAG, "Error sobreescribiendo ranura SAF: " + e.getMessage());
            return false;
        } finally {
            if (tempPure != null && tempPure.exists() && !tempPure.getAbsolutePath().equals(sourceFile.getAbsolutePath())) {
                try { tempPure.delete(); } catch (Exception ignored) {}
            }
            if (tempPreview != null && tempPreview.exists()) {
                try { tempPreview.delete(); } catch (Exception ignored) {}
            }
        }
    }
}
