package com.dronmxe.mtpbridge;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.mtp.MtpConstants;
import android.mtp.MtpDevice;
import android.mtp.MtpObjectInfo;
import android.mtp.MtpStorageInfo;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.concurrent.atomic.AtomicBoolean;

public class MtpHelper {

    private static final String TAG = "MtpHelper";
    private static final String ACTION_USB_PERMISSION = "com.dronmxe.mtpbridge.USB_PERMISSION";
    public static final int DJI_VENDOR_ID = 0x2CA3;

    public interface LogCallback {
        void onLog(String message);
        void onDeviceStatus(boolean connected, String description);
    }

    private final Context context;
    private final UsbManager usbManager;
    private final LogCallback callback;
    
    private final Object mtpLock = new Object();
    private UsbDevice currentDevice;
    private UsbDeviceConnection currentConnection;
    private MtpDevice mtpDevice;

    private final ExecutorService mtpExecutor = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService usbPoller = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean isConnecting = new AtomicBoolean(false);
    private volatile boolean isScanning = false;
    private volatile Boolean lastReportedConnected = null;
    private volatile String lastReportedDescription = null;
    private volatile String customWaypointPath = "Android/data/dji.go.v5/files/Waypoint";
    private final List<DeviceSlotInfo> cachedSlots = new ArrayList<>();

    private void emitDeviceStatus(boolean connected, String description) {
        String safeDesc = description != null ? description : "";
        if (lastReportedConnected != null && lastReportedConnected == connected && safeDesc.equals(lastReportedDescription)) {
            return;
        }
        lastReportedConnected = connected;
        lastReportedDescription = safeDesc;
        callback.onDeviceStatus(connected, safeDesc);
    }

    public void setCustomWaypointPath(String path) {
        this.customWaypointPath = (path != null && !path.trim().isEmpty()) ? path.trim() : "Android/data/dji.go.v5/files/Waypoint";
        try {
            context.getSharedPreferences("mtp_prefs", Context.MODE_PRIVATE)
                   .edit().putString("custom_waypoint_path", this.customWaypointPath).apply();
        } catch (Exception ignored) {}
        callback.onLog("[MTP] Ruta de búsqueda configurada: " + this.customWaypointPath);
    }

    public String getCustomWaypointPath() {
        return customWaypointPath != null ? customWaypointPath : "Android/data/dji.go.v5/files/Waypoint";
    }

    // Rutas candidatas para misiones en DJI RC 2 / RC Pro / DJI Fly
    private static final String[][] WAYPOINT_PATH_CANDIDATES = new String[][]{
            {"Android", "data", "dji.go.v5", "files", "Waypoint"},
            {"Android", "data", "dji.go.v5", "files", "waypoint"},
            {".dji.go.v5", "waypoint"},
            {".dji.go.v5", "Waypoint"},
            {"dji.go.v5", "waypoint"},
            {"dji.go.v5", "Waypoint"},
            {"DJI", "dji.go.v5", "DJI_WAYPOINT"},
            {"DJI", "DJI_WAYPOINT"},
            {"DJI_WAYPOINT"},
            {".waypoint"},
            {"waypoint"},
            {"Waypoint"},
            {"android", "data", "dji.go.v5", "files", "Waypoint"},
            {"android", "data", "dji.go.v5", "files", "waypoint"},
            {"Android", "data", "com.dji.industry.pilot", "files", "Waypoint"},
            {"Android", "data", "com.dji.industry.pilot", "files", "waypoint"},
            {"Android", "data", "dji.pilottwo", "files", "Waypoint"},
            {"Android", "data", "dji.pilottwo", "files", "waypoint"},
            {"DJI", "dji.go.v5", "files", "Waypoint"},
            {"DJI", "dji.go.v5", "files", "waypoint"},
            {"DJI", "Waypoint"},
            {"DJI", "waypoint"}
    };

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    if (device != null) {
                        callback.onLog("[USB] Permiso concedido.");
                        mtpExecutor.execute(() -> openMtpDevice(device));
                    }
                } else {
                    callback.onDeviceStatus(false, "Permiso USB denegado");
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                findAndConnectDevice();
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                synchronized (mtpLock) {
                    if (currentDevice != null && currentDevice.equals(device)) {
                        mtpExecutor.execute(() -> {
                            closeConnection();
                            callback.onDeviceStatus(false, "Desconectado");
                        });
                    }
                }
            }
        }
    };

    public MtpHelper(Context context, LogCallback callback) {
        this.context = context;
        this.usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        this.callback = callback;

        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            context.registerReceiver(usbReceiver, filter);
        }

        try {
            this.customWaypointPath = context.getSharedPreferences("mtp_prefs", Context.MODE_PRIVATE)
                    .getString("custom_waypoint_path", "Android/data/dji.go.v5/files/Waypoint");
        } catch (Exception ignored) {
            this.customWaypointPath = "Android/data/dji.go.v5/files/Waypoint";
        }

        // No usar polling periódico agresivo: Android notifica por BroadcastReceiver (USB_DEVICE_ATTACHED/DETACHED)
        // y el usuario tiene el botón manual de ↻ Reconectar. Esto evita que la pantalla se recargue a cada rato.
    }

    public void unregister() {
        try { usbPoller.shutdownNow(); } catch (Exception ignored) {}
        try { context.unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        mtpExecutor.execute(this::closeConnection);
    }

    private void closeConnection() {
        synchronized (mtpLock) {
            if (mtpDevice != null) {
                try { mtpDevice.close(); } catch (Exception ignored) {}
                mtpDevice = null;
            }
            if (currentConnection != null) {
                try { currentConnection.close(); } catch (Exception ignored) {}
                currentConnection = null;
            }
            currentDevice = null;
        }
    }

    public void forceReconnect() {
        closeConnection();
        findAndConnectDevice();
    }

    public static boolean isCandidateUsbDevice(UsbDevice dev) {
        if (dev == null) return false;
        if (dev.getDeviceClass() == UsbConstants.USB_CLASS_HUB) return false;

        int vid = dev.getVendorId();
        int pid = dev.getProductId();
        // Ignorar módem de radio interno C5 del propio DJI RC 2 (PID 0x1020 no es almacenamiento MTP)
        if (vid == DJI_VENDOR_ID && pid == 0x1020) {
            return false;
        }
        // VIDs conocidos: DJI (11427/0x2CA3), Google MTP (6353/0x18D1), Rockchip (8711/0x2207), MediaTek (3725), Qualcomm (1478)
        if (vid == DJI_VENDOR_ID || vid == 6353 || vid == 8711 || vid == 3725 || vid == 1478) {
            return true;
        }

        String prod = (dev.getProductName() != null) ? dev.getProductName().toLowerCase() : "";
        String mfg = (dev.getManufacturerName() != null) ? dev.getManufacturerName().toLowerCase() : "";
        if (prod.contains("dji") || prod.contains("rc 2") || prod.contains("rc2") || prod.contains("remote") || prod.contains("fly") || prod.contains("android")
                || mfg.contains("dji") || mfg.contains("rockchip") || mfg.contains("google")) {
            return true;
        }

        if (dev.getDeviceClass() == UsbConstants.USB_CLASS_STILL_IMAGE) return true;

        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            android.hardware.usb.UsbInterface intf = dev.getInterface(i);
            int ic = intf.getInterfaceClass();
            if (ic == UsbConstants.USB_CLASS_STILL_IMAGE || ic == 255) {
                return true;
            }
        }
        return false;
    }

    public void findAndConnectDevice() {
        synchronized (mtpLock) {
            if (mtpDevice != null && currentConnection != null) {
                try {
                    int[] sids = mtpDevice.getStorageIds();
                    if (sids != null && sids.length > 0) {
                        callback.onDeviceStatus(true, "DJI RC 2 Conectado y Listo");
                        return;
                    } else {
                        closeConnection();
                    }
                } catch (Exception ignored) {
                    closeConnection();
                }
            }
        }

        if (!isConnecting.compareAndSet(false, true)) {
            return;
        }

        mtpExecutor.execute(() -> {
            try {
                HashMap<String, UsbDevice> deviceList = usbManager.getDeviceList();
                UsbDevice targetDevice = null;

                // 1. Buscar coincidencia con criterios específicos de RC 2 / MTP
                for (UsbDevice dev : deviceList.values()) {
                    if (isCandidateUsbDevice(dev)) {
                        targetDevice = dev;
                        break;
                    }
                }

                // 2. Si no hubo coincidencia por filtro específico pero hay un dispositivo no-hub conectado por OTG
                if (targetDevice == null) {
                    for (UsbDevice dev : deviceList.values()) {
                        if (dev.getDeviceClass() != UsbConstants.USB_CLASS_HUB) {
                            targetDevice = dev;
                            callback.onLog("[USB] Dispositivo OTG conectado detectado: "
                                    + (dev.getProductName() != null ? dev.getProductName() : "Dispositivo USB")
                                    + " (VID:" + dev.getVendorId() + " PID:" + dev.getProductId() + ")");
                            break;
                        }
                    }
                }

                if (targetDevice == null) {
                    emitDeviceStatus(false, "RC 2 no detectado");
                    return;
                }

                callback.onLog("[USB] Vinculando RC 2: "
                        + (targetDevice.getProductName() != null ? targetDevice.getProductName() : "Control USB")
                        + " (VID=" + targetDevice.getVendorId() + ", PID=" + targetDevice.getProductId() + ")");

                if (usbManager.hasPermission(targetDevice)) {
                    openMtpDevice(targetDevice);
                } else {
                    callback.onLog("[USB] Solicitando permiso al sistema Android...");
                    int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
                    PendingIntent pi = PendingIntent.getBroadcast(context, 0, new Intent(ACTION_USB_PERMISSION), flags);
                    usbManager.requestPermission(targetDevice, pi);
                }
            } finally {
                isConnecting.set(false);
            }
        });
    }

    private void openMtpDevice(UsbDevice device) {
        synchronized (mtpLock) {
            if (mtpDevice != null && currentConnection != null) {
                try {
                    int[] existingIds = mtpDevice.getStorageIds();
                    if (existingIds != null && existingIds.length > 0) {
                        callback.onLog("[OK] DJI RC 2 reutilizando sesión MTP activa (" + existingIds.length + " unidades).");
                        callback.onDeviceStatus(true, "DJI RC 2 Conectado y Listo");
                        return;
                    }
                } catch (Exception ignored) {}
                closeConnection();
            }
        }

        callback.onLog("[MTP] Iniciando sesión con " + (device.getProductName() != null ? device.getProductName() : "RC 2") + "...");
        UsbDeviceConnection connection = usbManager.openDevice(device);
        if (connection == null) {
            callback.onDeviceStatus(false, "Fallo apertura USB");
            return;
        }

        MtpDevice mDevice = new MtpDevice(device);
        if (!mDevice.open(connection)) {
            callback.onDeviceStatus(false, "MTP Rechazada (¿Desbloqueado?)");
            try { connection.close(); } catch (Exception ignored) {}
            return;
        }

        // Bucle de detección de discos (Storage)
        int[] storageIds = null;
        for (int i = 0; i < 8; i++) {
            try {
                storageIds = mDevice.getStorageIds();
                if (storageIds != null && storageIds.length > 0) break;
            } catch (Exception ignored) {}
            callback.onLog("[MTP] Esperando unidades (" + (i + 1) + "/8)...");
            try { Thread.sleep(700); } catch (Exception ignored) {}
        }

        synchronized (mtpLock) {
            currentDevice = device;
            currentConnection = connection;
            mtpDevice = mDevice;
        }

        if (storageIds == null || storageIds.length == 0) {
            emitDeviceStatus(true, "Conectado (bloqueado)");
            callback.onLog("[!] RC 2 detectado pero bloqueado. Toca 'Transferencia de Archivos' en la pantalla del control.");
        } else {
            callback.onLog("[OK] DJI RC 2 Conectado con " + storageIds.length + " unidades.");
            emitDeviceStatus(true, "DJI RC 2 Conectado y Listo");
        }
    }

    public static class DeviceSlotInfo {
        public String guid = "";
        public String displayName = "";
        public String storageName = "";
        public long dateModified = 0;
        public long size = 0;
        public int kmzHandle = -1;
        public int folderHandle = -1;
        public int storageId = 0;
        public int wpCount = 0;
        public List<double[]> coords = new ArrayList<>();
        public String base64 = "";
    }

    private List<Integer> getPrioritizedStorageIds(MtpDevice device, int[] rawIds) {
        List<Integer> list = new ArrayList<>();
        if (rawIds == null) return list;
        List<Integer> others = new ArrayList<>();
        for (int id : rawIds) {
            try {
                MtpStorageInfo info = device.getStorageInfo(id);
                String desc = (info != null && info.getDescription() != null) ? info.getDescription().toLowerCase() : "";
                if (desc.contains("interno") || desc.contains("internal") || desc.contains("compartido") || desc.contains("shared")) {
                    list.add(0, id); // Memoria interna del RC 2 tiene máxima prioridad
                } else {
                    others.add(id);
                }
            } catch (Exception e) {
                others.add(id);
            }
        }
        list.addAll(others);
        return list;
    }

    public List<DeviceSlotInfo> getDeviceSlotsDetailed() {
        if (isScanning) return new ArrayList<>();
        isScanning = true;
        List<DeviceSlotInfo> slots = new ArrayList<>();
        MtpDevice device;
        synchronized (mtpLock) { device = mtpDevice; }
        if (device == null) {
            isScanning = false;
            mtpExecutor.execute(this::findAndConnectDevice);
            return slots;
        }

        try {
            int[] storageIds = null;
            // Si el control estaba bloqueado o recién conectado, reintentar varias veces sin reiniciar el bus
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    storageIds = device.getStorageIds();
                    if (storageIds != null && storageIds.length > 0) break;
                } catch (Exception ignored) {}
                if (attempt < 2) {
                    try { Thread.sleep(500); } catch (Exception ignored) {}
                }
            }

            if (storageIds == null || storageIds.length == 0) {
                emitDeviceStatus(true, "Conectado (bloqueado)");
                callback.onLog("[!] RC 2 en espera de permiso. Toca 'Transferencia de Archivos' en la pantalla del control RC 2 y luego pulsa ↻.");
                isScanning = false;
                return slots;
            }

            // Si encontró unidades, actualizar estado a listo
            emitDeviceStatus(true, "DJI RC 2 Conectado y Listo");

            List<Integer> prioritizedIds = getPrioritizedStorageIds(device, storageIds);
            Set<String> seen = new HashSet<>();
            for (int storageId : prioritizedIds) {
                MtpStorageInfo si = device.getStorageInfo(storageId);
                String storageName = (si != null && si.getDescription() != null && !si.getDescription().trim().isEmpty()) ? si.getDescription() : ("Unidad " + storageId);
                boolean isInternal = storageName.toLowerCase().contains("interno") || storageName.toLowerCase().contains("internal") || storageName.toLowerCase().contains("compartido");
                callback.onLog("[MTP] Escaneando unidad: " + storageName + (isInternal ? " [MEMORIA INTERNA RC 2]" : " [TARJETA SD]"));

                // Diagnóstico: listar lo que hay en la raíz de esta unidad
                int[] rootItems = device.getObjectHandles(storageId, 0, 0xFFFFFFFF);
                if (rootItems == null || rootItems.length == 0) {
                    rootItems = device.getObjectHandles(storageId, 0, 0);
                }
                if (rootItems != null && rootItems.length > 0) {
                    StringBuilder sb = new StringBuilder("[MTP] Carpetas raíz: ");
                    for (int rh : rootItems) {
                        MtpObjectInfo ri = device.getObjectInfo(rh);
                        if (ri != null && ri.getName() != null) sb.append(ri.getName()).append(", ");
                    }
                    callback.onLog(sb.toString());
                }

                int waypointHandle = -1;
                // Intento 0: Ruta personalizada configurada por el usuario
                if (customWaypointPath != null && !customWaypointPath.trim().isEmpty()) {
                    String cleanPath = customWaypointPath.trim().replaceAll("^/+|/+$", "");
                    String[] parts = cleanPath.split("[/\\\\]+");
                    waypointHandle = findHandleForPath(device, storageId, parts);
                    if (waypointHandle != -1) {
                        callback.onLog("[SCAN] ¡Ruta personalizada MTP encontrada!: " + customWaypointPath);
                    }
                }
                // Intento 1: Buscar por rutas predefinidas
                if (waypointHandle == -1) {
                    for (String[] path : WAYPOINT_PATH_CANDIDATES) {
                        waypointHandle = findHandleForPath(device, storageId, path);
                        if (waypointHandle != -1) break;
                    }
                }

                if (waypointHandle != -1) {
                    callback.onLog("[SCAN] ¡Carpeta Waypoint localizada!");
                    int[] items = device.getObjectHandles(storageId, 0, waypointHandle);
                    if (items != null) {
                        for (int h : items) {
                            MtpObjectInfo info = device.getObjectInfo(h);
                            if (info == null) continue;
                            String name = info.getName();
                            if (name == null) continue;
                            String baseName = name.toLowerCase().endsWith(".kmz") ? name.substring(0, name.length() - 4).toLowerCase() : name.toLowerCase();
                            if (seen.contains(baseName)) continue;

                            DeviceSlotInfo slot = new DeviceSlotInfo();
                            slot.guid = name.endsWith(".kmz") ? name.substring(0, name.length() - 4) : name;
                            slot.storageId = storageId;
                            slot.dateModified = info.getDateModified() * 1000L;
                            slot.size = info.getCompressedSize();

                            boolean isDirectKmz = name.toLowerCase().endsWith(".kmz");
                            if (isDirectKmz) {
                                slot.kmzHandle = h;
                                slot.folderHandle = waypointHandle;
                            } else {
                                slot.folderHandle = h;
                                int[] sub = device.getObjectHandles(storageId, 0, h);
                                StringBuilder sbSub = new StringBuilder();
                                if (sub != null && sub.length > 0) {
                                    for (int sh : sub) {
                                        MtpObjectInfo subObj = device.getObjectInfo(sh);
                                        if (subObj != null && subObj.getName() != null) {
                                            String sname = subObj.getName();
                                            sbSub.append(sname).append("(size=").append(subObj.getCompressedSize()).append("), ");
                                            if (sname.equalsIgnoreCase("image")) {
                                                int[] imgSubs = device.getObjectHandles(storageId, 0, sh);
                                                if (imgSubs != null && imgSubs.length > 0) {
                                                    for (int ish : imgSubs) {
                                                        MtpObjectInfo iInfo = device.getObjectInfo(ish);
                                                        if (iInfo != null) {
                                                            sbSub.append("image/").append(iInfo.getName()).append("(size=").append(iInfo.getCompressedSize()).append("), ");
                                                        }
                                                    }
                                                }
                                            }
                                            if (sname.toLowerCase().endsWith(".kmz") || sname.toLowerCase().endsWith(".kml") || sname.toLowerCase().endsWith(".wpml")) {
                                                if (slot.kmzHandle == -1 || sname.toLowerCase().endsWith(".kmz")) {
                                                    slot.kmzHandle = sh; 
                                                    slot.size = subObj.getCompressedSize();
                                                }
                                            }
                                        }
                                    }
                                }
                                callback.onLog("[SCAN-SUB] " + name + " -> [" + sbSub.toString() + "]");
                            }

                            if (name.equalsIgnoreCase("map_preview") || name.equalsIgnoreCase("image") || name.equalsIgnoreCase("cache")
                                    || name.equalsIgnoreCase("kmzTemp") || name.equalsIgnoreCase("capability")) {
                                continue;
                            }

                            if (slot.kmzHandle != -1) {
                                int readSize = (int) slot.size;
                                if (readSize <= 0 || readSize > 5000000) {
                                    readSize = 1000000;
                                }
                                byte[] data = device.getObject(slot.kmzHandle, readSize);
                                if (data != null && data.length > 0) {
                                    KmzParsedInfo pi = parseKmzFast(data);
                                    callback.onLog("[SCAN-PARSE] " + slot.guid + ": name='" + pi.missionName + "', wp=" + pi.wpCount);
                                    slot.wpCount = pi.wpCount;
                                    slot.displayName = pi.missionName;
                                    slot.coords = pi.coords;
                                    if (slot.coords.isEmpty()) {
                                        slot.base64 = android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP);
                                    }
                                }
                                if (slot.displayName == null || slot.displayName.isEmpty()) slot.displayName = slot.guid;
                                slots.add(slot);
                                seen.add(baseName);
                                callback.onLog("[SCAN] Ranura reconocida: " + slot.displayName + " (" + slot.guid + ") [" + slot.wpCount + " WP]");
                            } else {
                                callback.onLog("[SCAN] Objeto ignorado sin KMZ: " + name + " (handle=" + h + ")");
                            }
                        }
                    }
                }
            }
            Collections.sort(slots, (a, b) -> Long.compare(b.dateModified, a.dateModified));

            // Deduplicación para reflejar exactamente lo que DJI Fly muestra en el RC 2:
            // Deduplicar únicamente por GUID para evitar que una misma ranura se duplique por folder/file
            List<DeviceSlotInfo> deduplicatedSlots = new ArrayList<>();
            Set<String> seenGuids = new HashSet<>();
            for (DeviceSlotInfo s : slots) {
                String cleanGuid = s.guid != null ? s.guid.trim().toLowerCase() : "";
                if (cleanGuid.endsWith(".kmz")) cleanGuid = cleanGuid.substring(0, cleanGuid.length() - 4);
                if (seenGuids.contains(cleanGuid)) continue;

                deduplicatedSlots.add(s);
                seenGuids.add(cleanGuid);
            }
            slots = deduplicatedSlots;

            synchronized (cachedSlots) {
                cachedSlots.clear();
                cachedSlots.addAll(slots);
            }
        } catch (Exception e) {
            callback.onLog("[ERR] Escaneo: " + e.getMessage());
        } finally {
            isScanning = false;
        }
        return slots;
    }

    private int findHandleForPath(MtpDevice device, int storageId, String[] pathParts) {
        int currentHandle = 0xFFFFFFFF; // Usar -1 (0xFFFFFFFF) como raíz
        for (String part : pathParts) {
            int foundHandle = -1;
            int[] children = device.getObjectHandles(storageId, 0, currentHandle);
            if ((children == null || children.length == 0) && currentHandle == 0xFFFFFFFF) {
                children = device.getObjectHandles(storageId, 0, 0);
            }
            if (children == null) return -1;
            for (int h : children) {
                MtpObjectInfo info = device.getObjectInfo(h);
                if (info != null && info.getName() != null && part.equalsIgnoreCase(info.getName().trim())) {
                    foundHandle = h; break;
                }
            }
            if (foundHandle == -1) return -1;
            currentHandle = foundHandle;
        }
        return currentHandle;
    }

    public KmzParsedInfo parseKmzFast(byte[] data) {
        KmzParsedInfo info = new KmzParsedInfo();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().toLowerCase();
                if (name.endsWith("waylines.wpml") || (info.wpCount == 0 && (name.endsWith(".wpml") || name.endsWith(".kml")))) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096]; int r;
                    while ((r = zis.read(buf)) != -1) baos.write(buf, 0, r);
                    String xml = baos.toString("UTF-8");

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

    public static class KmzParsedInfo {
        public int wpCount = 0;
        public String missionName = "";
        public List<double[]> coords = new ArrayList<>();
    }

    public List<RemoteKmzFile> scanDownloadKmzFiles() {
        List<RemoteKmzFile> result = new ArrayList<>();
        MtpDevice device; synchronized (mtpLock) { device = mtpDevice; }
        if (device == null) return result;
        try {
            int[] storageIds = device.getStorageIds();
            if (storageIds == null) return result;
            for (int sid : storageIds) {
                int h = findHandleForPath(device, sid, new String[]{"Download"});
                if (h == -1) continue;
                int[] files = device.getObjectHandles(sid, 0, h);
                if (files != null) {
                    for (int fh : files) {
                        MtpObjectInfo fi = device.getObjectInfo(fh);
                        if (fi != null && fi.getName() != null && fi.getName().toLowerCase().endsWith(".kmz")) {
                            boolean exists = false;
                            for (RemoteKmzFile existing : result) {
                                if (existing.name.equalsIgnoreCase(fi.getName())) {
                                    exists = true; break;
                                }
                            }
                            if (!exists) {
                                RemoteKmzFile r = new RemoteKmzFile();
                                r.name = fi.getName(); r.size = fi.getCompressedSize();
                                r.dateModified = fi.getDateModified() * 1000L; r.handle = fh;
                                result.add(r);
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return result;
    }

    public static class RemoteKmzFile { public String name = ""; long size = 0; long dateModified = 0; int handle = -1; }

    public byte[] readRemoteBytes(int handle, int size) {
        MtpDevice device; synchronized (mtpLock) { device = mtpDevice; }
        if (device == null || handle <= 0) return null;
        try {
            if (size > 0 && size < 15000000) {
                return device.getObject(handle, size);
            }
        } catch (Exception ignored) {}
        return null;
    }

    public String readSlotKmzBase64(int handle, int size) {
        byte[] data = readRemoteBytes(handle, size);
        if (data != null && data.length > 0) {
            return android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP);
        }
        return "";
    }

    public boolean isDeviceConnected() {
        synchronized (mtpLock) {
            return mtpDevice != null;
        }
    }

    public int findWaypointHandle(MtpDevice device, int storageId) {
        if (customWaypointPath != null && !customWaypointPath.trim().isEmpty()) {
            String cleanPath = customWaypointPath.trim().replaceAll("^/+|/+$", "");
            String[] parts = cleanPath.split("[/\\\\]+");
            int h = findHandleForPath(device, storageId, parts);
            if (h != -1) return h;
        }
        for (String[] path : WAYPOINT_PATH_CANDIDATES) {
            int h = findHandleForPath(device, storageId, path);
            if (h != -1) return h;
        }
        return -1;
    }

    private boolean injectKmzIntoStorage(MtpDevice device, int storageId, int waypointHandle, String slotGuid, File fileToSend) {
        try {
            int folderHandle = -1;
            int directFileHandle = -1;
            String existingKmzName = null;

            String baseGuid = slotGuid.endsWith(".kmz") ? slotGuid.substring(0, slotGuid.length() - 4) : slotGuid;
            String kmzFileName = baseGuid + ".kmz";

            // 0. Si ya tenemos la ranura en caché, usar sus handles directamente
            synchronized (cachedSlots) {
                for (DeviceSlotInfo cs : cachedSlots) {
                    String cGuid = cs.guid.endsWith(".kmz") ? cs.guid.substring(0, cs.guid.length() - 4) : cs.guid;
                    if (cGuid.equalsIgnoreCase(baseGuid) && cs.storageId == storageId) {
                        if (cs.folderHandle != -1 && cs.folderHandle != waypointHandle) {
                            folderHandle = cs.folderHandle;
                        } else if (cs.kmzHandle != -1) {
                            directFileHandle = cs.kmzHandle;
                        }
                        break;
                    }
                }
            }

            // 1. Buscar en waypointHandle si la ranura existe como carpeta o como archivo directo
            if (folderHandle == -1 && directFileHandle == -1) {
                int[] items = device.getObjectHandles(storageId, 0, waypointHandle);
                if (items != null) {
                    for (int h : items) {
                        MtpObjectInfo info = device.getObjectInfo(h);
                        if (info == null || info.getName() == null) continue;
                        String iname = info.getName().trim();

                        boolean isDirect = iname.toLowerCase().endsWith(".kmz");
                        if (iname.equalsIgnoreCase(kmzFileName) || iname.equalsIgnoreCase(baseGuid)) {
                            if (isDirect) {
                                directFileHandle = h;
                            } else {
                                folderHandle = h;
                            }
                        }
                    }
                }
            }

            // 2. Si la ranura original era un archivo directo en waypointHandle (sin subcarpeta)
            if (folderHandle == -1 && directFileHandle != -1) {
                callback.onLog("[MTP] Ranura directa localizada en RC 2: " + kmzFileName + ". Reemplazando archivo directo...");
                device.deleteObject(directFileHandle);
                try { Thread.sleep(100); } catch (Exception ignored) {}

                MtpObjectInfo.Builder fb = new MtpObjectInfo.Builder();
                fb.setName(kmzFileName);
                fb.setParent(waypointHandle);
                fb.setStorageId(storageId);
                fb.setCompressedSize(fileToSend.length());
                fb.setFormat(MtpConstants.FORMAT_UNDEFINED);

                MtpObjectInfo sent = device.sendObjectInfo(fb.build());
                if (sent == null) {
                    callback.onLog("[ERR] No se pudo crear el archivo directo " + kmzFileName + " en RC 2");
                    return false;
                }
                try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(fileToSend, ParcelFileDescriptor.MODE_READ_ONLY)) {
                    boolean sentOk = device.sendObject(sent.getObjectHandle(), (int) fileToSend.length(), pfd);
                    callback.onLog("[MTP] Transmisión directa (" + fileToSend.length() + " B): " + (sentOk ? "✅ ÉXITO" : "❌ FALLÓ"));
                    return sentOk;
                }
            }

            // 3. Si existe un archivo directo huérfano con el mismo nombre en la raíz de waypoints, eliminarlo para evitar misiones duplicadas
            if (directFileHandle != -1) {
                callback.onLog("[MTP] Eliminando archivo huérfano para evitar duplicados...");
                device.deleteObject(directFileHandle);
                try { Thread.sleep(50); } catch (Exception ignored) {}
            }

            // 4. Si no existe la carpeta del slot, crearla
            if (folderHandle == -1) {
                MtpObjectInfo.Builder b = new MtpObjectInfo.Builder();
                b.setName(baseGuid);
                b.setParent(waypointHandle);
                b.setStorageId(storageId);
                b.setFormat(MtpConstants.FORMAT_ASSOCIATION);
                MtpObjectInfo created = device.sendObjectInfo(b.build());
                if (created != null) {
                    folderHandle = created.getObjectHandle();
                    callback.onLog("[MTP] Ranura nueva creada en RC 2: " + baseGuid);
                } else {
                    callback.onLog("[ERR] No se pudo crear la carpeta del slot " + baseGuid);
                    return false;
                }
            } else {
                callback.onLog("[MTP] Ranura existente localizada en RC 2: " + baseGuid);
            }

            // 5. Limpiar únicamente los .kmz anteriores dentro del slot (preservando image/ShotSnap.json)
            int[] sub = device.getObjectHandles(storageId, 0, folderHandle);
            if (sub != null && sub.length > 0) {
                for (int sh : sub) {
                    MtpObjectInfo sInfo = device.getObjectInfo(sh);
                    if (sInfo != null && sInfo.getName() != null && sInfo.getName().toLowerCase().endsWith(".kmz")) {
                        device.deleteObject(sh);
                    }
                }
            }
            try { Thread.sleep(80); } catch (Exception ignored) {}

            String targetFileName = kmzFileName;

            // 6. Inyectar el nuevo KMZ nativo DJI Fly
            MtpObjectInfo.Builder fb = new MtpObjectInfo.Builder();
            fb.setName(targetFileName);
            fb.setParent(folderHandle);
            fb.setStorageId(storageId);
            fb.setCompressedSize(fileToSend.length());
            fb.setFormat(MtpConstants.FORMAT_UNDEFINED);

            MtpObjectInfo sent = device.sendObjectInfo(fb.build());

            // Estrategia de recuperación si sendObjectInfo retorna null (archivo todavía bloqueado o en caché)
            if (sent == null) {
                callback.onLog("[WARN] sendObjectInfo retornó NULL. Recreando ranura limpia en RC 2...");
                try {
                    deleteMtpObjectRecursive(device, storageId, folderHandle);
                    Thread.sleep(150);
                } catch (Exception ignored) {}

                MtpObjectInfo.Builder rb = new MtpObjectInfo.Builder();
                rb.setName(baseGuid);
                rb.setParent(waypointHandle);
                rb.setStorageId(storageId);
                rb.setFormat(MtpConstants.FORMAT_ASSOCIATION);
                MtpObjectInfo recreated = device.sendObjectInfo(rb.build());
                if (recreated != null) {
                    folderHandle = recreated.getObjectHandle();
                    fb.setParent(folderHandle);
                    sent = device.sendObjectInfo(fb.build());
                }
            }

            if (sent == null) {
                callback.onLog("[ERR] No se pudo registrar el nuevo KMZ en RC 2.");
                return false;
            }

            try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(fileToSend, ParcelFileDescriptor.MODE_READ_ONLY)) {
                boolean sentOk = device.sendObject(sent.getObjectHandle(), (int) fileToSend.length(), pfd);
                callback.onLog("[MTP] Transmisión de bytes (" + fileToSend.length() + " B): " + (sentOk ? "✅ ÉXITO" : "❌ FALLÓ"));
                return sentOk;
            }
        } catch (Exception e) {
            callback.onLog("[ERR] Fallo al inyectar en storage " + storageId + ": " + e.getMessage());
            return false;
        }
    }

    public boolean overwriteMissionKmz(String slotGuid, File localFile) {
        MtpDevice device; synchronized (mtpLock) { device = mtpDevice; }
        if (device == null) {
            callback.onLog("[ERR] Control RC 2 no conectado por MTP. Ejecutando inyección en almacenamiento local...");
            return overwriteLocalWaypointFallback(slotGuid, localFile);
        }
        if (localFile == null || !localFile.exists()) {
            callback.onLog("[ERR] Archivo origen inexistente: " + (localFile != null ? localFile.getName() : "null"));
            return false;
        }

        File fileToSend = null;
        try {
            String missionTitle = localFile.getName().replace(".kmz", "").replace(".kml", "");
            callback.onLog("[MTP] Empaquetando KMZ DJI Fly nativo (WPML 1.0.6) para: " + localFile.getName());
            fileToSend = WpmlKmzBuilder.buildPureDjiKmz(localFile, context.getCacheDir(), missionTitle);

            int[] storageIds = device.getStorageIds();
            if (storageIds == null || storageIds.length == 0) {
                callback.onLog("[ERR] RC 2 sin unidades de almacenamiento accesibles.");
                return false;
            }

            List<Integer> prioritizedIds = getPrioritizedStorageIds(device, storageIds);

            // PASO 1: Localizar la unidad de almacenamiento donde reside exactamente esta ranura
            int targetStorageId = -1;
            int targetWaypointHandle = -1;
            String baseGuid = slotGuid.endsWith(".kmz") ? slotGuid.substring(0, slotGuid.length() - 4) : slotGuid;

            // Revisar primero en la caché de escaneo reciente
            synchronized (cachedSlots) {
                for (DeviceSlotInfo cs : cachedSlots) {
                    String cGuid = cs.guid.endsWith(".kmz") ? cs.guid.substring(0, cs.guid.length() - 4) : cs.guid;
                    if (cGuid.equalsIgnoreCase(baseGuid)) {
                        targetStorageId = cs.storageId;
                        targetWaypointHandle = findWaypointHandle(device, cs.storageId);
                        break;
                    }
                }
            }

            if (targetStorageId == -1 || targetWaypointHandle == -1) {
                for (int sId : prioritizedIds) {
                    int wHandle = findWaypointHandle(device, sId);
                    if (wHandle != -1) {
                        int[] items = device.getObjectHandles(sId, 0, wHandle);
                        if (items != null) {
                            for (int h : items) {
                                MtpObjectInfo info = device.getObjectInfo(h);
                                if (info != null && info.getName() != null) {
                                    String iname = info.getName().trim();
                                    if (iname.equalsIgnoreCase(baseGuid) || iname.equalsIgnoreCase(baseGuid + ".kmz")) {
                                        targetStorageId = sId;
                                        targetWaypointHandle = wHandle;
                                        break;
                                    }
                                }
                            }
                        }
                        if (targetStorageId != -1) break;
                    }
                }
            }

            // PASO 2: Si no existía previamente, usar la primera unidad disponible (Memoria Interna preferida)
            if (targetStorageId == -1) {
                for (int sId : prioritizedIds) {
                    int wHandle = findWaypointHandle(device, sId);
                    if (wHandle != -1) {
                        targetStorageId = sId;
                        targetWaypointHandle = wHandle;
                        break;
                    }
                }
            }

            if (targetStorageId != -1 && targetWaypointHandle != -1) {
                MtpStorageInfo si = device.getStorageInfo(targetStorageId);
                String storageName = (si != null && si.getDescription() != null && !si.getDescription().trim().isEmpty()) ? si.getDescription() : ("Unidad " + targetStorageId);
                callback.onLog("[MTP] Sobreescribiendo slot '" + slotGuid + "' en: " + storageName + "...");
                boolean ok = injectKmzIntoStorage(device, targetStorageId, targetWaypointHandle, slotGuid, fileToSend);
                if (ok) {
                    // Generar y subir miniatura 800x480 a waypoint/map_preview/<GUID>.jpg (como Alos-no/DJI-Mission-Installer)
                    try {
                        List<WpmlKmzBuilder.Waypoint> wps = WpmlKmzBuilder.extractWaypoints(fileToSend);
                        File tempPreview = new File(context.getCacheDir(), baseGuid + "_preview.jpg");
                        File genPreview = Rc2PreviewGenerator.generateMissionPreviewJpg(tempPreview, missionTitle, wps);
                        if (genPreview != null && genPreview.exists()) {
                            boolean prevOk = uploadPreviewToMapPreview(device, targetStorageId, targetWaypointHandle, baseGuid, genPreview);
                            callback.onLog(prevOk
                                    ? "[MTP] 🖼️ Miniatura actualizada en map_preview/" + baseGuid + ".jpg"
                                    : "[WARN] No se pudo subir la miniatura a map_preview/" + baseGuid + ".jpg");
                            try { genPreview.delete(); } catch (Exception ignored) {}
                        }
                    } catch (Exception pEx) {
                        callback.onLog("[WARN] Error generando miniatura RC 2: " + pEx.getMessage());
                    }

                    callback.onLog("[OK] 🎉 ¡Misión " + localFile.getName() + " sobreescrita con éxito en RC 2!");
                    callback.onLog("[DJI FLY] ⚠️ En el RC 2: si DJI Fly está abierto, ciérralo en apps recientes (desliza hacia arriba) y ábrelo de nuevo para refrescar las misiones.");
                    return true;
                } else {
                    callback.onLog("[ERR] Falló la inyección en la unidad " + storageName);
                    return false;
                }
            } else {
                callback.onLog("[ERR] No se encontró ninguna carpeta de Waypoint válida en el RC 2.");
                return false;
            }
        } catch (Exception e) {
            callback.onLog("[ERR] Excepción en sobreescritura MTP: " + e.getMessage());
            return false;
        } finally {
            if (fileToSend != null && fileToSend.exists() && fileToSend.getAbsolutePath().contains(context.getCacheDir().getAbsolutePath())) {
                try { fileToSend.delete(); } catch (Exception ignored) {}
            }
        }
    }

    private boolean overwriteLocalWaypointFallback(String slotGuid, File localFile) {
        try {
            String missionTitle = Rc2StorageManager.extractMissionTitleFromFile(localFile);
            File fileToSend = WpmlKmzBuilder.buildPureDjiKmz(localFile, context.getCacheDir(), missionTitle);
            List<File> candidates = new ArrayList<>();
            candidates.add(new File("/storage/emulated/0/Android/data/dji.go.v5/files/waypoint"));
            candidates.add(new File("/storage/emulated/0/Android/data/dji.go.v5/files/Waypoint"));
            candidates.add(new File("/sdcard/Android/data/dji.go.v5/files/waypoint"));
            candidates.add(new File("/sdcard/Android/data/dji.go.v5/files/Waypoint"));
            candidates.add(new File("/storage/emulated/0/.dji.go.v5/waypoint"));
            candidates.add(new File("/sdcard/.dji.go.v5/waypoint"));
            candidates.add(new File("/storage/emulated/0/.waypoint"));
            candidates.add(new File("/sdcard/.waypoint"));

            try {
                File storage = new File("/storage");
                if (storage.exists() && storage.isDirectory()) {
                    File[] mounts = storage.listFiles();
                    if (mounts != null) {
                        for (File m : mounts) {
                            if (m.isDirectory() && !m.getName().equals("emulated") && !m.getName().equals("self")) {
                                candidates.add(new File(m, "Android/data/dji.go.v5/files/waypoint"));
                                candidates.add(new File(m, "Android/data/dji.go.v5/files/Waypoint"));
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}

            boolean written = false;
            for (File cDir : candidates) {
                try {
                    if (cDir.exists() && cDir.isDirectory()) {
                        File sDir = new File(cDir, slotGuid);
                        if (!sDir.exists()) sDir.mkdirs();
                        File dest = new File(sDir, slotGuid + ".kmz");

                        // Limpiar archivos anteriores en la ranura
                        File[] oldFiles = sDir.listFiles();
                        if (oldFiles != null) {
                            for (File of : oldFiles) {
                                if (of.getName().toLowerCase().endsWith(".kmz") || of.getName().toLowerCase().endsWith(".jpg") || of.getName().toLowerCase().endsWith(".png")) {
                                    try { of.delete(); } catch (Exception ignored) {}
                                }
                            }
                        }

                        try (FileInputStream in = new FileInputStream(fileToSend);
                             FileOutputStream out = new FileOutputStream(dest)) {
                            byte[] buf = new byte[8192];
                            int r;
                            while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
                            written = true;
                        } catch (Exception ioEx) {
                            // Shell fallback para evadir restricciones de Android 11 en Android/data
                            try {
                                Process p = Runtime.getRuntime().exec(new String[]{
                                    "sh", "-c", "mkdir -p \"" + sDir.getAbsolutePath() + "\" && cp -f \"" + fileToSend.getAbsolutePath() + "\" \"" + dest.getAbsolutePath() + "\" && chmod 666 \"" + dest.getAbsolutePath() + "\""
                                });
                                p.waitFor();
                                if (dest.exists() && dest.length() > 0) written = true;
                            } catch (Exception ignored) {}
                        }

                        if (written) {
                            dest.setLastModified(System.currentTimeMillis());
                            sDir.setLastModified(System.currentTimeMillis());
                            callback.onLog("[OK] ✅ Misión sobreescrita en: " + dest.getAbsolutePath());
                            break; // DETENER: Escrito en la primera carpeta válida, NUNCA duplicar
                        }
                    }
                } catch (Exception e) {
                    callback.onLog("[WARN] No se pudo escribir en " + cDir.getAbsolutePath() + ": " + e.getMessage());
                }
            }

            if (written) {
                callback.onLog("[OK] 🎉 Sobreescritura completada en almacenamiento interno del RC 2.");
                callback.onLog("[DJI FLY] ⚠️ En el RC 2: Cierra DJI Fly en apps recientes (desliza hacia arriba) y ábrelo de nuevo para ver los cambios.");
                return true;
            } else {
                callback.onLog("[ERR] No se pudo escribir en las carpetas de DJI Fly en el RC 2.");
                return false;
            }
        } catch (Exception e) {
            callback.onLog("[ERR] Excepción en fallback local: " + e.getMessage());
            return false;
        }
    }

    public boolean deleteDeviceSlot(String slotGuid) {
        MtpDevice device; synchronized (mtpLock) { device = mtpDevice; }
        if (device == null || slotGuid == null) return false;
        try {
            int[] storageIds = device.getStorageIds();
            if (storageIds == null) return false;
            String baseGuid = slotGuid.endsWith(".kmz") ? slotGuid.substring(0, slotGuid.length() - 4).trim() : slotGuid.trim();
            boolean deleted = false;

            for (int sid : storageIds) {
                int waypointHandle = -1;
                if (customWaypointPath != null && !customWaypointPath.trim().isEmpty()) {
                    String cleanPath = customWaypointPath.trim().replaceAll("^/+|/+$", "");
                    String[] parts = cleanPath.split("[/\\\\]+");
                    waypointHandle = findHandleForPath(device, sid, parts);
                }
                if (waypointHandle == -1) {
                    for (String[] path : WAYPOINT_PATH_CANDIDATES) {
                        waypointHandle = findHandleForPath(device, sid, path);
                        if (waypointHandle != -1) break;
                    }
                }
                if (waypointHandle == -1) continue;

                int[] items = device.getObjectHandles(sid, 0, waypointHandle);
                if (items == null) continue;
                for (int h : items) {
                    MtpObjectInfo info = device.getObjectInfo(h);
                    if (info == null || info.getName() == null) continue;
                    String iname = info.getName().trim();
                    String iBase = iname.endsWith(".kmz") ? iname.substring(0, iname.length() - 4).trim() : iname;

                    if (baseGuid.equalsIgnoreCase(iBase)) {
                        deleteMtpObjectRecursive(device, sid, h);
                        deleted = true;
                    }
                }
            }
            return deleted;
        } catch (Exception e) {
            callback.onLog("[ERR] deleteDeviceSlot: " + e.getMessage());
        }
        return false;
    }

    public void deleteMtpObjectRecursive(MtpDevice device, int storageId, int handle) {
        if (device == null || handle <= 0) return;
        try {
            int[] children = device.getObjectHandles(storageId, 0, handle);
            if (children != null && children.length > 0) {
                for (int ch : children) {
                    deleteMtpObjectRecursive(device, storageId, ch);
                }
            }
            device.deleteObject(handle);
        } catch (Exception ignored) {}
    }

    public String dumpWaypointTreeRaw() {
        StringBuilder sb = new StringBuilder();
        MtpDevice device; synchronized (mtpLock) { device = mtpDevice; }
        if (device == null) return "NO_DEVICE";
        try {
            int[] sids = device.getStorageIds();
            if (sids == null) return "NO_STORAGE";
            for (int sid : sids) {
                int wh = findWaypointHandle(device, sid);
                sb.append("STORAGE ").append(sid).append(" waypointHandle=").append(wh).append("\n");
                if (wh != -1) dumpTree(device, sid, wh, "  ", sb, 0);
                // Carpetas hermanas de Waypoint (p.ej. map_preview) para diagnóstico
                int parent = findHandleForPath(device, sid, new String[]{"Android", "data", "dji.go.v5", "files"});
                if (parent != -1) {
                    int[] kids = device.getObjectHandles(sid, 0, parent);
                    if (kids != null) {
                        sb.append("  [files/]: ");
                        for (int k : kids) { MtpObjectInfo i = device.getObjectInfo(k); if (i != null) sb.append(i.getName()).append(", "); }
                        sb.append("\n");
                    }
                }
            }
        } catch (Exception e) { sb.append("ERR ").append(e.getMessage()); }
        return sb.toString();
    }

    private void dumpTree(MtpDevice device, int sid, int handle, String indent, StringBuilder sb, int depth) {
        if (depth > 3) return;
        int[] kids = device.getObjectHandles(sid, 0, handle);
        if (kids == null) return;
        for (int k : kids) {
            MtpObjectInfo i = device.getObjectInfo(k);
            if (i == null) continue;
            boolean dir = i.getFormat() == MtpConstants.FORMAT_ASSOCIATION;
            sb.append(indent).append(dir ? "[D] " : "    ").append(i.getName())
              .append("  size=").append(i.getCompressedSize())
              .append("  mod=").append(new java.util.Date(i.getDateModified() * 1000L)).append("\n");
            if (dir) dumpTree(device, sid, k, indent + "  ", sb, depth + 1);
        }
    }

    private boolean uploadPreviewToMapPreview(MtpDevice device, int storageId, int waypointHandle, String baseGuid, File jpgFile) {
        try {
            if (device == null || waypointHandle == -1 || jpgFile == null || !jpgFile.exists()) return false;
            int mapPreviewHandle = -1;
            int[] wpItems = device.getObjectHandles(storageId, 0, waypointHandle);
            if (wpItems != null) {
                for (int h : wpItems) {
                    MtpObjectInfo info = device.getObjectInfo(h);
                    if (info != null && info.getName() != null && info.getName().trim().equalsIgnoreCase("map_preview")) {
                        mapPreviewHandle = h;
                        break;
                    }
                }
            }
            if (mapPreviewHandle == -1) {
                MtpObjectInfo.Builder dirB = new MtpObjectInfo.Builder();
                dirB.setName("map_preview");
                dirB.setParent(waypointHandle);
                dirB.setStorageId(storageId);
                dirB.setFormat(MtpConstants.FORMAT_ASSOCIATION);
                MtpObjectInfo created = device.sendObjectInfo(dirB.build());
                if (created == null) return false;
                mapPreviewHandle = created.getObjectHandle();
            }

            // Estructura real del RC 2: waypoint/map_preview/<GUID>/<GUID>.jpg
            int guidPreviewDirHandle = -1;
            int[] mpChildren = device.getObjectHandles(storageId, 0, mapPreviewHandle);
            if (mpChildren != null) {
                for (int ch : mpChildren) {
                    MtpObjectInfo cInfo = device.getObjectInfo(ch);
                    if (cInfo != null && cInfo.getName() != null && cInfo.getName().trim().equalsIgnoreCase(baseGuid)) {
                        guidPreviewDirHandle = ch;
                        break;
                    }
                }
            }
            if (guidPreviewDirHandle == -1) {
                MtpObjectInfo.Builder subDirB = new MtpObjectInfo.Builder();
                subDirB.setName(baseGuid);
                subDirB.setParent(mapPreviewHandle);
                subDirB.setStorageId(storageId);
                subDirB.setFormat(MtpConstants.FORMAT_ASSOCIATION);
                MtpObjectInfo createdSub = device.sendObjectInfo(subDirB.build());
                if (createdSub == null) return false;
                guidPreviewDirHandle = createdSub.getObjectHandle();
            }

            String jpgName = baseGuid + ".jpg";
            int[] prevItems = device.getObjectHandles(storageId, 0, guidPreviewDirHandle);
            if (prevItems != null) {
                for (int ph : prevItems) {
                    MtpObjectInfo pInfo = device.getObjectInfo(ph);
                    if (pInfo != null && pInfo.getName() != null && pInfo.getName().toLowerCase().endsWith(".jpg")) {
                        device.deleteObject(ph);
                        try { Thread.sleep(60); } catch (Exception ignored) {}
                    }
                }
            }

            MtpObjectInfo.Builder fb = new MtpObjectInfo.Builder();
            fb.setName(jpgName);
            fb.setParent(guidPreviewDirHandle);
            fb.setStorageId(storageId);
            fb.setCompressedSize(jpgFile.length());
            fb.setFormat(MtpConstants.FORMAT_EXIF_JPEG);

            MtpObjectInfo sent = device.sendObjectInfo(fb.build());
            if (sent == null) return false;
            try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(jpgFile, ParcelFileDescriptor.MODE_READ_ONLY)) {
                return device.sendObject(sent.getObjectHandle(), (int) jpgFile.length(), pfd);
            }
        } catch (Exception e) {
            return false;
        }
    }

    public boolean createNewMissionSlot(File localFile) {
        return overwriteMissionKmz(java.util.UUID.randomUUID().toString().toUpperCase(), localFile);
    }
}
