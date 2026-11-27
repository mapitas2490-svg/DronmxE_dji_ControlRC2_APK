package com.dronmxe.mtpbridge;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.*;

/**
 * Simulación end-to-end del almacenamiento de DJI RC 2 (DJI Fly Waypoint):
 * - 3 ranuras GUID existentes + carpeta auxiliar map_preview
 * - Importación de KML conservando el nombre original
 * - Conversión a Pure DJI KMZ (WPML 1.0.6, droneEnumValue=91, RTH nativo)
 * - Sobrescritura en ranura existente del RC 2 sin duplicados y heredando nombre
 */
public class Rc2SimulationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private File rc2WaypointDir;
    private File cacheDir;
    private File downloadsDir;

    private static final String SLOT_1 = "A1111111-1111-1111-1111-111111111111";
    private static final String SLOT_2 = "B2222222-2222-2222-2222-222222222222";
    private static final String SLOT_3 = "C3333333-3333-3333-3333-333333333333";

    @Before
    public void setUp() throws Exception {
        rc2WaypointDir = tempFolder.newFolder("rc2_sim", "Android", "data", "dji.go.v5", "files", "waypoint");
        cacheDir = tempFolder.newFolder("cache");
        downloadsDir = tempFolder.newFolder("Download");

        // Crear 3 ranuras existentes simulando un DJI RC 2 real
        createSimulatedRc2Slot(SLOT_1, "Mision_RC2_01", Arrays.asList(
                new WpmlKmzBuilder.Waypoint(-99.130, 19.430, 50),
                new WpmlKmzBuilder.Waypoint(-99.131, 19.431, 50)
        ));
        createSimulatedRc2Slot(SLOT_2, "Mision_RC2_02", Arrays.asList(
                new WpmlKmzBuilder.Waypoint(-99.140, 19.440, 60),
                new WpmlKmzBuilder.Waypoint(-99.141, 19.441, 60)
        ));
        createSimulatedRc2Slot(SLOT_3, "Mision_RC2_03", Arrays.asList(
                new WpmlKmzBuilder.Waypoint(-99.150, 19.450, 70),
                new WpmlKmzBuilder.Waypoint(-99.151, 19.451, 70)
        ));

        // Crear carpeta auxiliar map_preview como la que genera DJI Fly en el RC 2
        File mapPreview = new File(rc2WaypointDir, "map_preview");
        assertTrue(mapPreview.mkdirs());
        try (FileOutputStream fos = new FileOutputStream(new File(mapPreview, "thumb.jpg"))) {
            fos.write(new byte[]{1, 2, 3, 4});
        }
    }

    private void createSimulatedRc2Slot(String guid, String missionName, List<WpmlKmzBuilder.Waypoint> wps) throws Exception {
        File slotFolder = new File(rc2WaypointDir, guid);
        assertTrue(slotFolder.mkdirs());

        // Simular subcarpeta image/ con miniatura existente del RC 2
        File imgDir = new File(slotFolder, "image");
        assertTrue(imgDir.mkdirs());
        try (FileOutputStream fos = new FileOutputStream(new File(imgDir, "preview.jpg"))) {
            fos.write(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9});
        }

        File tempKml = new File(cacheDir, missionName + ".kml");
        try (FileOutputStream fos = new FileOutputStream(tempKml)) {
            fos.write(WpmlKmzBuilder.generateDocKml(missionName, wps).getBytes(StandardCharsets.UTF_8));
        }
        File pure = WpmlKmzBuilder.buildPureDjiKmz(tempKml, cacheDir, missionName);
        File dest = new File(slotFolder, guid + ".kmz");
        try (FileInputStream in = new FileInputStream(pure); FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
        }
    }

    @Test
    public void testRc2Simulation_ScansAllThreeSlotsAndIgnoresMapPreview() {
        List<MtpHelper.DeviceSlotInfo> slots = Rc2StorageManager.scanWaypointDirectory(rc2WaypointDir);
        assertEquals("Debe detectar exactamente las 3 ranuras del RC 2 sin map_preview", 3, slots.size());

        boolean found1 = false, found2 = false, found3 = false;
        for (MtpHelper.DeviceSlotInfo s : slots) {
            if (SLOT_1.equals(s.guid) && "Mision_RC2_01".equals(s.displayName)) found1 = true;
            if (SLOT_2.equals(s.guid) && "Mision_RC2_02".equals(s.displayName)) found2 = true;
            if (SLOT_3.equals(s.guid) && "Mision_RC2_03".equals(s.displayName)) found3 = true;
        }
        assertTrue("Debe encontrar ranura 1", found1);
        assertTrue("Debe encontrar ranura 2", found2);
        assertTrue("Debe encontrar ranura 3", found3);
    }

    @Test
    public void testRc2Simulation_ImportNamedKmlAndOverwriteSlotPreservingNameAndRc2Format() throws Exception {
        // 1. Usuario sube un KML llamado "Poligono_Rancho_Norte.kml"
        File uploadedKml = new File(downloadsDir, "Poligono_Rancho_Norte.kml");
        String kmlXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n" +
                "  <Document>\n" +
                "    <name>Poligono_Rancho_Norte</name>\n" +
                "    <Placemark>\n" +
                "      <LineString>\n" +
                "        <coordinates>\n" +
                "          -99.200000,19.500000,80.0\n" +
                "          -99.201000,19.500000,80.0\n" +
                "          -99.201000,19.501000,80.0\n" +
                "          -99.200000,19.501000,80.0\n" +
                "        </coordinates>\n" +
                "      </LineString>\n" +
                "    </Placemark>\n" +
                "  </Document>\n" +
                "</kml>";
        try (FileOutputStream fos = new FileOutputStream(uploadedKml)) {
            fos.write(kmlXml.getBytes(StandardCharsets.UTF_8));
        }

        assertEquals("Poligono_Rancho_Norte", Rc2StorageManager.extractMissionTitleFromFile(uploadedKml));

        // 2. Sobreescribir la ranura SLOT_2 en el RC 2 simulado con el KML importado
        boolean overwritten = Rc2StorageManager.overwriteSlotInDirectory(rc2WaypointDir, SLOT_2, uploadedKml, cacheDir);
        assertTrue("La sobrescritura en RC 2 simulado debe ser exitosa", overwritten);

        // 3. Verificar que el archivo <SLOT_2>/<SLOT_2>.kmz es Pure DJI KMZ válido para RC 2
        File overwrittenKmz = new File(new File(rc2WaypointDir, SLOT_2), SLOT_2 + ".kmz");
        assertTrue("Debe existir el KMZ sobreescrito con el GUID original", overwrittenKmz.exists());

        // Verificar que la carpeta image/ de la ranura no fue destruida
        File imgPreview = new File(new File(new File(rc2WaypointDir, SLOT_2), "image"), "preview.jpg");
        assertTrue("La subcarpeta image/ de miniatura debe preservarse al sobreescribir", imgPreview.exists());

        // Verificar que se generó la miniatura oficial en la estructura real del RC 2: waypoint/map_preview/<GUID>/<GUID>.jpg
        File mapPreviewJpg = new File(new File(new File(rc2WaypointDir, "map_preview"), SLOT_2), SLOT_2 + ".jpg");
        assertTrue("Debe generarse la miniatura en waypoint/map_preview/<GUID>/<GUID>.jpg", mapPreviewJpg.exists());
        assertTrue("La miniatura JPEG debe tener contenido válido", mapPreviewJpg.length() > 10);

        boolean hasDocKml = false;
        String templateXml = "";
        String waylinesXml = "";
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(overwrittenKmz))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if ("doc.kml".equals(e.getName())) hasDocKml = true;
                if ("wpmz/template.kml".equals(e.getName())) templateXml = readZipEntry(zis);
                if ("wpmz/waylines.wpml".equals(e.getName())) waylinesXml = readZipEntry(zis);
            }
        }

        assertFalse("Pure DJI KMZ para RC 2 NO debe incluir doc.kml en la raíz", hasDocKml);
        assertTrue("template.kml debe heredar el nombre del KML", templateXml.contains("Poligono_Rancho_Norte"));
        assertTrue("waylines.wpml debe heredar el nombre del KML", waylinesXml.contains("Poligono_Rancho_Norte"));
        assertTrue("template.kml debe usar droneEnumValue=91", templateXml.contains("<wpml:droneEnumValue>91</wpml:droneEnumValue>"));
        assertTrue("waylines.wpml debe usar droneEnumValue=91", waylinesXml.contains("<wpml:droneEnumValue>91</wpml:droneEnumValue>"));
        assertTrue("Debe configurar RTH nativo (executeLostAction + goHome)",
                waylinesXml.contains("<wpml:exitOnRCLost>executeLostAction</wpml:exitOnRCLost>")
                        && waylinesXml.contains("<wpml:executeRCLostAction>goHome</wpml:executeRCLostAction>"));

        // 4. Re-escanear el RC 2 simulado: debe seguir con 3 ranuras exactas y SLOT_2 renombrada con 4 waypoints
        List<MtpHelper.DeviceSlotInfo> afterSlots = Rc2StorageManager.scanWaypointDirectory(rc2WaypointDir);
        assertEquals("Después de sobreescribir debe haber exactamente 3 ranuras (sin duplicados)", 3, afterSlots.size());

        MtpHelper.DeviceSlotInfo updatedSlot2 = null;
        for (MtpHelper.DeviceSlotInfo s : afterSlots) {
            if (SLOT_2.equals(s.guid)) updatedSlot2 = s;
        }
        assertNotNull("SLOT_2 debe seguir existiendo", updatedSlot2);
        assertEquals("SLOT_2 debe mostrar el nombre heredado del KML", "Poligono_Rancho_Norte", updatedSlot2.displayName);
        assertEquals("SLOT_2 debe tener los 4 waypoints del KML importado", 4, updatedSlot2.wpCount);
    }

    private String readZipEntry(ZipInputStream zis) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int r;
        while ((r = zis.read(buf)) != -1) baos.write(buf, 0, r);
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }
}
