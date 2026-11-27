package com.dronmxe.mtpbridge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Gestor de almacenamiento local para DJI RC 2 (y simulador RC 2).
 * Permite escanear ranuras reales de DJI Fly (Android/data/dji.go.v5/files/waypoint)
 * y sobreescribirlas con paquetes Pure DJI KMZ (WPML 1.0.6) conservando el nombre de la misión.
 */
public class Rc2StorageManager {

    public static final String[] DEFAULT_DJI_WAYPOINT_DIRS = new String[]{
            "/storage/emulated/0/Android/data/dji.go.v5/files/waypoint",
            "/storage/emulated/0/Android/data/dji.go.v5/files/Waypoint",
            "/sdcard/Android/data/dji.go.v5/files/waypoint",
            "/sdcard/Android/data/dji.go.v5/files/Waypoint",
            "/storage/emulated/0/.dji.go.v5/waypoint",
            "/sdcard/.dji.go.v5/waypoint"
    };

    public static String extractMissionTitleFromFile(File file) {
        if (file == null) return "Mision_dronmxE";
        String name = file.getName();
        if (name == null || name.trim().isEmpty()) return "Mision_dronmxE";
        String clean = name.trim();
        if (clean.toLowerCase().endsWith(".kmz") || clean.toLowerCase().endsWith(".kml")) {
            clean = clean.substring(0, clean.length() - 4).trim();
        }
        return clean.isEmpty() ? "Mision_dronmxE" : clean;
    }

    public static MtpHelper.KmzParsedInfo parseKmzBytes(byte[] data) {
        MtpHelper.KmzParsedInfo info = new MtpHelper.KmzParsedInfo();
        if (data == null || data.length == 0) return info;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().toLowerCase();
                if (name.endsWith("waylines.wpml") || (info.wpCount == 0 && (name.endsWith(".wpml") || name.endsWith(".kml")))) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int r;
                    while ((r = zis.read(buf)) != -1) baos.write(buf, 0, r);
                    String xml = new String(baos.toByteArray(), StandardCharsets.UTF_8);

                    if (info.missionName.isEmpty() || info.missionName.equalsIgnoreCase("Document")) {
                        int s = xml.indexOf("<wpml:missionName>");
                        if (s != -1) {
                            int e = xml.indexOf("</wpml:missionName>", s);
                            if (e != -1) {
                                String n = xml.substring(s + 18, e).replace("<![CDATA[", "").replace("]]>", "").trim();
                                if (!n.isEmpty()) info.missionName = n;
                            }
                        }
                    }
                    if (info.missionName.isEmpty() || info.missionName.equalsIgnoreCase("Document")) {
                        int s = xml.indexOf("<name>");
                        if (s != -1) {
                            int e = xml.indexOf("</name>", s);
                            if (e != -1) {
                                String n = xml.substring(s + 6, e).trim();
                                if (!n.equalsIgnoreCase("wpmz") && !n.equalsIgnoreCase("Document") && !n.contains("Trayectoria")) {
                                    info.missionName = n;
                                }
                            }
                        }
                    }

                    List<double[]> pts = new ArrayList<>();
                    int pStart = 0;
                    while ((pStart = xml.indexOf("<Placemark", pStart)) != -1) {
                        int pEnd = xml.indexOf("</Placemark>", pStart);
                        if (pEnd == -1) break;
                        int cStart = xml.indexOf("<coordinates>", pStart);
                        if (cStart != -1 && cStart < pEnd) {
                            int cEnd = xml.indexOf("</coordinates>", cStart);
                            if (cEnd != -1 && cEnd <= pEnd) {
                                String cText = xml.substring(cStart + 13, cEnd).trim();
                                String[] tokens = cText.split("[,\\s]+");
                                if (tokens.length >= 2) {
                                    try {
                                        double lon = Double.parseDouble(tokens[0].trim());
                                        double lat = Double.parseDouble(tokens[1].trim());
                                        if (!Double.isNaN(lon) && !Double.isNaN(lat) && (lon != 0.0 || lat != 0.0)) {
                                            pts.add(new double[]{lon, lat});
                                        }
                                    } catch (Exception ignored) {}
                                }
                            }
                        }
                        pStart = pEnd + 12;
                    }
                    if (!pts.isEmpty()) {
                        info.wpCount = pts.size();
                        info.coords = pts;
                    }
                }
            }
        } catch (Exception ignored) {}
        return info;
    }

    /**
     * Escanea todas las ranuras de misiones en una carpeta Waypoint de DJI Fly (real o simulada).
     * Soporta tanto carpetas <GUID>/<GUID>.kmz como archivos directos <GUID>.kmz.
     * Ignora carpetas auxiliares como map_preview, image, cache o temporales.
     */
    public static List<MtpHelper.DeviceSlotInfo> scanWaypointDirectory(File waypointRoot) {
        List<MtpHelper.DeviceSlotInfo> slots = new ArrayList<>();
        if (waypointRoot == null || !waypointRoot.exists() || !waypointRoot.isDirectory()) {
            return slots;
        }
        File[] children = waypointRoot.listFiles();
        if (children == null) {
            // Fallback shell para Android 11 en RC 2 si Java listFiles() retorna null por Scoped Storage
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", "ls -1 \"" + waypointRoot.getAbsolutePath() + "\""});
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
                List<File> shellFiles = new ArrayList<>();
                String line;
                while ((line = br.readLine()) != null) {
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty()) shellFiles.add(new File(waypointRoot, trimmed));
                }
                p.waitFor();
                if (!shellFiles.isEmpty()) {
                    children = shellFiles.toArray(new File[0]);
                }
            } catch (Exception ignored) {}
        }
        if (children == null) return slots;

        Set<String> seenGuids = new HashSet<>();
        for (File item : children) {
            if (item == null) continue;
            String name = item.getName();
            if (name == null || name.startsWith(".")) continue;
            String lower = name.toLowerCase();
            if (lower.equals("map_preview") || lower.equals("image") || lower.equals("cache")
                    || lower.equals("kmztemp") || lower.equals("capability")
                    || lower.startsWith("pure_dji_") || lower.startsWith("rc2_dl_") || lower.startsWith("dump_")) {
                continue;
            }

            File kmzFile = null;
            String guid = name;

            if (item.isDirectory()) {
                File[] subFiles = item.listFiles();
                if (subFiles != null) {
                    for (File sf : subFiles) {
                        if (sf.isFile() && sf.getName().toLowerCase().endsWith(".kmz")) {
                            kmzFile = sf;
                            if (sf.getName().equalsIgnoreCase(name + ".kmz")) {
                                break;
                            }
                        }
                    }
                }
            } else if (item.isFile() && lower.endsWith(".kmz")) {
                kmzFile = item;
                guid = name.substring(0, name.length() - 4);
            }

            if (kmzFile == null || !kmzFile.exists()) continue;

            String normGuid = guid.trim().toLowerCase();
            if (seenGuids.contains(normGuid)) continue;
            seenGuids.add(normGuid);

            MtpHelper.DeviceSlotInfo slot = new MtpHelper.DeviceSlotInfo();
            slot.guid = guid;
            slot.displayName = guid;
            slot.dateModified = kmzFile.lastModified();
            slot.size = kmzFile.length();

            if (kmzFile.length() > 0 && kmzFile.length() < 5_000_000) {
                try (FileInputStream fis = new FileInputStream(kmzFile)) {
                    byte[] data = new byte[(int) kmzFile.length()];
                    int read = 0;
                    while (read < data.length) {
                        int r = fis.read(data, read, data.length - read);
                        if (r == -1) break;
                        read += r;
                    }
                    MtpHelper.KmzParsedInfo pi = parseKmzBytes(data);
                    if (pi != null) {
                        if (pi.missionName != null && !pi.missionName.trim().isEmpty()
                                && !pi.missionName.equalsIgnoreCase("Document")) {
                            slot.displayName = pi.missionName.trim();
                        }
                        slot.wpCount = pi.wpCount;
                        slot.coords = pi.coords;
                    }
                } catch (Exception ignored) {}
            }
            slots.add(slot);
        }

        Collections.sort(slots, (a, b) -> Long.compare(b.dateModified, a.dateModified));
        return slots;
    }

    /**
     * Sobreescribe una ranura del RC 2 (carpeta <GUID>/<GUID>.kmz o archivo directo)
     * empaquetando previamente el archivo origen como Pure DJI KMZ (WPML 1.0.6, droneEnumValue=91)
     * y heredando el nombre de la misión local.
     */
    public static boolean overwriteSlotInDirectory(File waypointRoot, String slotGuid, File sourceFile, File cacheDir) {
        if (waypointRoot == null || !waypointRoot.exists() || !waypointRoot.isDirectory()) return false;
        if (slotGuid == null || slotGuid.trim().isEmpty()) return false;
        if (sourceFile == null || !sourceFile.exists()) return false;

        String cleanGuid = slotGuid.trim();
        if (cleanGuid.toLowerCase().endsWith(".kmz")) {
            cleanGuid = cleanGuid.substring(0, cleanGuid.length() - 4);
        }

        File tempPure = null;
        try {
            String missionTitle = extractMissionTitleFromFile(sourceFile);
            File workCache = (cacheDir != null && cacheDir.exists()) ? cacheDir : waypointRoot;
            tempPure = WpmlKmzBuilder.buildPureDjiKmz(sourceFile, workCache, missionTitle);
            File fileToWrite = (tempPure != null && tempPure.exists()) ? tempPure : sourceFile;

            File slotFolder = new File(waypointRoot, cleanGuid);
            File directKmz = new File(waypointRoot, cleanGuid + ".kmz");

            File destKmz;
            if (!slotFolder.exists() && directKmz.exists() && directKmz.isFile()) {
                destKmz = directKmz;
            } else {
                if (!slotFolder.exists()) slotFolder.mkdirs();
                // Limpiar .kmz anteriores dentro de la ranura sin destruir subcarpetas auxiliares
                File[] oldFiles = slotFolder.listFiles();
                if (oldFiles != null) {
                    for (File of : oldFiles) {
                        if (of.isFile() && of.getName().toLowerCase().endsWith(".kmz")) {
                            try { of.delete(); } catch (Exception ignored) {}
                        }
                    }
                }
                destKmz = new File(slotFolder, cleanGuid + ".kmz");
            }

            boolean ok = false;
            try (FileInputStream in = new FileInputStream(fileToWrite);
                 FileOutputStream out = new FileOutputStream(destKmz)) {
                byte[] buf = new byte[8192];
                int len;
                while ((len = in.read(buf)) > 0) {
                    out.write(buf, 0, len);
                }
                out.flush();
                ok = true;
            } catch (Exception ioEx) {
                try {
                    Process p = Runtime.getRuntime().exec(new String[]{
                            "sh", "-c", "cp -f \"" + fileToWrite.getAbsolutePath() + "\" \"" + destKmz.getAbsolutePath() + "\" && chmod 666 \"" + destKmz.getAbsolutePath() + "\""
                    });
                    p.waitFor();
                    if (destKmz.exists() && destKmz.length() > 0) ok = true;
                } catch (Exception ignored) {}
            }

            if (ok) {
                long now = System.currentTimeMillis();
                destKmz.setLastModified(now);
                if (slotFolder.exists()) slotFolder.setLastModified(now);

                // Generar y guardar la miniatura en la estructura real del RC 2: waypoint/map_preview/<GUID>/<GUID>.jpg
                try {
                    File mapPreviewSlotDir = new File(new File(waypointRoot, "map_preview"), cleanGuid);
                    if (!mapPreviewSlotDir.exists()) mapPreviewSlotDir.mkdirs();
                    File previewJpg = new File(mapPreviewSlotDir, cleanGuid + ".jpg");
                    List<WpmlKmzBuilder.Waypoint> wps = WpmlKmzBuilder.extractWaypoints(fileToWrite);
                    Rc2PreviewGenerator.generateMissionPreviewJpg(previewJpg, missionTitle, wps);
                } catch (Exception ignored) {}
            }
            return ok;
        } catch (Exception e) {
            return false;
        } finally {
            if (tempPure != null && tempPure.exists() && !tempPure.getAbsolutePath().equals(sourceFile.getAbsolutePath())) {
                try { tempPure.delete(); } catch (Exception ignored) {}
            }
        }
    }
}
