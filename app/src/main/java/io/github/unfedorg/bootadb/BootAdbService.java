package io.github.unfedorg.bootadb;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.UserManager;
import android.provider.Settings;
import android.util.Log;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.conscrypt.Conscrypt;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.text.SimpleDateFormat;
import java.util.Base64;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbStream;

/**
 * Foreground service that enables wireless ADB on boot, discovers the local TLS port via mDNS,
 * connects to 127.0.0.1 over TLS, executes commands from commands.txt, logs to last_run.log,
 * and stops itself immediately.
 */
public class BootAdbService extends Service {
    private static final String TAG = "BootAdbService";
    private static final String CHANNEL_ID = "boot_adb_channel";
    private static final int NOTIFICATION_ID = 1001;

    private static final long NETWORK_TIMEOUT_SEC = 60;
    private static final long MDNS_TIMEOUT_SEC = 30;
    private static final String ADB_TLS_SERVICE_TYPE = "_adb-tls-connect._tcp";

    private static final String FILE_ADB_KEY = "adbkey";
    private static final String FILE_ADB_KEY_PUB = "adbkey.pub";
    private static final String FILE_COMMANDS = "commands.txt";
    private static final String FILE_LOG = "last_run.log";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startAsForeground();

        if (!running.compareAndSet(false, true)) {
            Log.i(TAG, "BootAdbService is already running; ignoring duplicate start.");
            return START_NOT_STICKY;
        }

        executor.execute(() -> {
            StringBuilder logBuf = new StringBuilder();
            File filesDir = null;
            try {
                appendLog(logBuf, "BootAdbService started");

                UserManager userManager = getSystemService(UserManager.class);
                if (userManager != null && !userManager.isUserUnlocked()) {
                    appendLog(logBuf, "User storage is still locked (Direct Boot); skipping until BOOT_COMPLETED.");
                    return;
                }

                filesDir = getExternalFilesDir(null);
                if (filesDir == null) {
                    appendLog(logBuf, "ERROR: getExternalFilesDir(null) returned null.");
                    return;
                }

                if (!waitForNetwork(logBuf)) {
                    appendLog(logBuf, "ERROR: Network connection timed out after " + NETWORK_TIMEOUT_SEC + "s.");
                    return;
                }

                if (!enableWirelessDebugging(logBuf)) {
                    return;
                }

                int port = discoverAdbTlsPort(logBuf);
                if (port <= 0) {
                    appendLog(logBuf, "ERROR: Failed to discover " + ADB_TLS_SERVICE_TYPE + " port within " + MDNS_TIMEOUT_SEC + "s.");
                    return;
                }

                connectAndExecute(filesDir, port, logBuf);
            } catch (Throwable t) {
                appendLog(logBuf, "FATAL ERROR: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                Log.e(TAG, "Unexpected error in BootAdbService", t);
            } finally {
                writeLogFile(filesDir, logBuf.toString());
                running.set(false);
                stopForegroundCompat();
                stopSelf();
            }
        });

        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }

    private void startAsForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Boot ADB",
                    NotificationManager.IMPORTANCE_LOW
            );
            nm.createNotificationChannel(channel);
        }

        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("BootAdb")
                .setContentText("Running startup ADB commands...")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    @SuppressWarnings("deprecation")
    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
    }

    private boolean waitForNetwork(StringBuilder logBuf) throws InterruptedException {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            appendLog(logBuf, "ERROR: ConnectivityManager unavailable.");
            return false;
        }

        if (isWifiOrEthernetConnected(cm)) {
            appendLog(logBuf, "Network already connected (Wi-Fi/Ethernet).");
            return true;
        }

        appendLog(logBuf, "Waiting for Wi-Fi or Ethernet connection (timeout: " + NETWORK_TIMEOUT_SEC + "s)...");
        CountDownLatch latch = new CountDownLatch(1);
        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (hasWifiOrEthernet(caps)) {
                    latch.countDown();
                }
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                if (hasWifiOrEthernet(caps)) {
                    latch.countDown();
                }
            }
        };

        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build();

        cm.registerNetworkCallback(request, callback);
        try {
            if (isWifiOrEthernetConnected(cm)) {
                appendLog(logBuf, "Network connected (Wi-Fi/Ethernet).");
                return true;
            }
            boolean connected = latch.await(NETWORK_TIMEOUT_SEC, TimeUnit.SECONDS);
            if (connected) {
                appendLog(logBuf, "Network connection established.");
            }
            return connected;
        } finally {
            try {
                cm.unregisterNetworkCallback(callback);
            } catch (Exception ignored) {
            }
        }
    }

    private boolean isWifiOrEthernetConnected(ConnectivityManager cm) {
        Network active = cm.getActiveNetwork();
        if (active != null && hasWifiOrEthernet(cm.getNetworkCapabilities(active))) {
            return true;
        }
        for (Network net : cm.getAllNetworks()) {
            if (hasWifiOrEthernet(cm.getNetworkCapabilities(net))) {
                return true;
            }
        }
        return false;
    }

    private boolean hasWifiOrEthernet(NetworkCapabilities caps) {
        return caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
    }

    private boolean enableWirelessDebugging(StringBuilder logBuf) {
        try {
            Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 1);
            appendLog(logBuf, "Enabled wireless debugging (adb_wifi_enabled = 1).");
            return true;
        } catch (SecurityException e) {
            appendLog(logBuf, "ERROR: Missing WRITE_SECURE_SETTINGS permission: " + e.getMessage());
            return false;
        }
    }

    private int discoverAdbTlsPort(StringBuilder logBuf) throws InterruptedException {
        NsdManager nsdManager = (NsdManager) getSystemService(Context.NSD_SERVICE);
        if (nsdManager == null) {
            appendLog(logBuf, "ERROR: NsdManager unavailable.");
            return -1;
        }

        appendLog(logBuf, "Discovering mDNS service " + ADB_TLS_SERVICE_TYPE + " (timeout: " + MDNS_TIMEOUT_SEC + "s)...");
        CountDownLatch latch = new CountDownLatch(1);
        AtomicInteger resolvedPort = new AtomicInteger(-1);
        AtomicBoolean resolving = new AtomicBoolean(false);

        NsdManager.DiscoveryListener discoveryListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                appendLog(logBuf, "mDNS startDiscoveryFailed: " + errorCode);
                latch.countDown();
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
            }

            @Override
            public void onDiscoveryStarted(String serviceType) {
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (resolvedPort.get() > 0 || !resolving.compareAndSet(false, true)) {
                    return;
                }
                nsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                    @Override
                    public void onResolveFailed(NsdServiceInfo failedInfo, int errorCode) {
                        appendLog(logBuf, "mDNS resolveFailed (" + failedInfo.getServiceName() + "): " + errorCode);
                        resolving.set(false);
                    }

                    @Override
                    public void onServiceResolved(NsdServiceInfo info) {
                        int port = info.getPort();
                        if (port > 0) {
                            resolvedPort.compareAndSet(-1, port);
                            appendLog(logBuf, "Resolved ADB TLS port: " + port);
                            latch.countDown();
                        } else {
                            resolving.set(false);
                        }
                    }
                });
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
            }
        };

        nsdManager.discoverServices(ADB_TLS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        try {
            latch.await(MDNS_TIMEOUT_SEC, TimeUnit.SECONDS);
            return resolvedPort.get();
        } finally {
            try {
                nsdManager.stopServiceDiscovery(discoveryListener);
            } catch (Exception ignored) {
            }
        }
    }

    private void connectAndExecute(File filesDir, int port, StringBuilder logBuf) throws Exception {
        File keyFile = new File(filesDir, FILE_ADB_KEY);
        File pubFile = new File(filesDir, FILE_ADB_KEY_PUB);
        File cmdFile = new File(filesDir, FILE_COMMANDS);

        if (!keyFile.isFile()) {
            appendLog(logBuf, "ERROR: Missing " + keyFile.getAbsolutePath());
            return;
        }
        if (!pubFile.isFile()) {
            appendLog(logBuf, "ERROR: Missing " + pubFile.getAbsolutePath());
            return;
        }
        if (!cmdFile.isFile()) {
            appendLog(logBuf, "ERROR: Missing " + cmdFile.getAbsolutePath());
            return;
        }

        if (Security.getProvider("Conscrypt") == null) {
            Security.insertProviderAt(Conscrypt.newProvider(), 1);
        }

        PrivateKey privateKey = loadPrivateKey(keyFile);
        PublicKey publicKey = loadPublicKey(pubFile, privateKey);
        X509Certificate certificate = buildSelfSignedCertificate(privateKey, publicKey);

        LocalAdbConnectionManager adbManager = new LocalAdbConnectionManager(privateKey, certificate);
        try {
            appendLog(logBuf, "Connecting via TLS to 127.0.0.1:" + port + "...");
            boolean connected = adbManager.connect("127.0.0.1", port);
            if (!connected) {
                appendLog(logBuf, "ERROR: ADB TLS connection returned false.");
                return;
            }
            appendLog(logBuf, "ADB TLS connected.");
            executeCommandsFile(adbManager, cmdFile, logBuf);
        } finally {
            try {
                adbManager.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void executeCommandsFile(LocalAdbConnectionManager adbManager, File cmdFile, StringBuilder logBuf)
            throws IOException {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(cmdFile), StandardCharsets.UTF_8))) {
            String line;
            int lineNum = 0;
            while ((line = reader.readLine()) != null) {
                lineNum++;
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("//")) {
                    continue;
                }

                if (trimmed.startsWith("adb shell ")) {
                    trimmed = trimmed.substring("adb shell ".length()).trim();
                }
                if (trimmed.isEmpty()) {
                    continue;
                }

                if (trimmed.equals("sleep") || trimmed.startsWith("sleep ")) {
                    handleSleepCommand(trimmed, lineNum, logBuf);
                    continue;
                }

                try (AdbStream stream = adbManager.openStream("shell:" + trimmed)) {
                    String output = readStreamOutput(stream);
                    appendLog(logBuf, "[Line " + lineNum + "] OK: " + trimmed
                            + (output.isEmpty() ? "" : " | output: " + output.trim()));
                } catch (Exception e) {
                    appendLog(logBuf, "[Line " + lineNum + "] ERROR: " + trimmed
                            + " | " + e.getClass().getSimpleName() + ": " + e.getMessage());
                }
            }
        }
    }

    private void handleSleepCommand(String command, int lineNum, StringBuilder logBuf) {
        String arg = command.length() > 5 ? command.substring(5).trim() : "";
        try {
            double seconds = Double.parseDouble(arg);
            if (seconds > 0) {
                Thread.sleep((long) (seconds * 1000L));
            }
            appendLog(logBuf, "[Line " + lineNum + "] SLEEP: " + seconds + "s");
        } catch (NumberFormatException e) {
            appendLog(logBuf, "[Line " + lineNum + "] ERROR: Invalid sleep duration in '" + command + "'");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            appendLog(logBuf, "[Line " + lineNum + "] ERROR: Sleep interrupted");
        }
    }

    private static PrivateKey loadPrivateKey(File keyFile) throws Exception {
        String pem = readAllUtf8(new FileInputStream(keyFile));
        String base64 = pem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s+", "");
        byte[] der = Base64.getDecoder().decode(base64);
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
        return KeyFactory.getInstance("RSA").generatePrivate(spec);
    }

    private static PublicKey loadPublicKey(File pubFile, PrivateKey privateKey) throws Exception {
        String content = readAllUtf8(new FileInputStream(pubFile)).trim();
        if (!content.isEmpty()) {
            String base64Part = content.split("\\s+")[0];
            byte[] decoded = Base64.getDecoder().decode(base64Part);
            if (decoded.length == 524) {
                ByteBuffer buf = ByteBuffer.wrap(decoded).order(ByteOrder.LITTLE_ENDIAN);
                buf.getInt(); // lenWords
                buf.getInt(); // n0inv

                byte[] modulusLe = new byte[256];
                buf.get(modulusLe);
                BigInteger modulus = new BigInteger(1, reverseBytes(modulusLe));

                buf.position(buf.position() + 256); // skip rr

                byte[] exponentLe = new byte[4];
                buf.get(exponentLe);
                BigInteger exponent = new BigInteger(1, reverseBytes(exponentLe));

                return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent));
            }
        }
        if (privateKey instanceof RSAPrivateCrtKey) {
            RSAPrivateCrtKey crt = (RSAPrivateCrtKey) privateKey;
            return KeyFactory.getInstance("RSA")
                    .generatePublic(new RSAPublicKeySpec(crt.getModulus(), crt.getPublicExponent()));
        }
        throw new IllegalArgumentException("Invalid adbkey.pub format and cannot derive public key.");
    }

    private static X509Certificate buildSelfSignedCertificate(PrivateKey privateKey, PublicKey publicKey)
            throws Exception {
        long now = System.currentTimeMillis();
        Date notBefore = new Date(now - 24L * 60 * 60 * 1000);
        Date notAfter = new Date(now + 10L * 365 * 24 * 60 * 60 * 1000);
        BigInteger serial = new BigInteger(64, new SecureRandom());
        X500Name owner = new X500Name("CN=BootAdb");

        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                owner, serial, notBefore, notAfter, owner, publicKey);
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(privateKey);
        X509CertificateHolder holder = builder.build(signer);
        return new JcaX509CertificateConverter().getCertificate(holder);
    }

    private static byte[] reverseBytes(byte[] src) {
        byte[] dst = new byte[src.length];
        for (int i = 0; i < src.length; i++) {
            dst[i] = src[src.length - 1 - i];
        }
        return dst;
    }

    private static String readStreamOutput(AdbStream stream) throws IOException {
        try (InputStream input = stream.openInputStream();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            while (true) {
                int n;
                try {
                    n = input.read(buf);
                } catch (IOException e) {
                    // libadb-android throws IOException("Stream closed.") on EOF for commands with no output
                    if (stream.isClosed() || (e.getMessage() != null && e.getMessage().contains("Stream closed"))) {
                        break;
                    }
                    throw e;
                }
                if (n == -1) {
                    break;
                }
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String readAllUtf8(InputStream in) throws IOException {
        try (InputStream input = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = input.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void appendLog(StringBuilder logBuf, String message) {
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        String line = ts + " " + message;
        Log.i(TAG, message);
        logBuf.append(line).append('\n');
    }

    private static void writeLogFile(File filesDir, String content) {
        if (filesDir == null) {
            return;
        }
        File logFile = new File(filesDir, FILE_LOG);
        try (Writer writer = new OutputStreamWriter(new FileOutputStream(logFile, false), StandardCharsets.UTF_8)) {
            writer.write(content);
        } catch (IOException e) {
            Log.e(TAG, "Failed to write " + logFile.getAbsolutePath(), e);
        }
    }

    private static final class LocalAdbConnectionManager extends AbsAdbConnectionManager {
        private final PrivateKey privateKey;
        private final Certificate certificate;

        LocalAdbConnectionManager(PrivateKey privateKey, Certificate certificate) {
            super();
            this.privateKey = privateKey;
            this.certificate = certificate;
        }

        @Override
        protected PrivateKey getPrivateKey() {
            return privateKey;
        }

        @Override
        protected Certificate getCertificate() {
            return certificate;
        }

        @Override
        protected String getDeviceName() {
            return "BootAdb";
        }
    }
}
