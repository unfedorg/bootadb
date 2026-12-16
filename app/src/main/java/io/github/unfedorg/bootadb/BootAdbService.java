package io.github.unfedorg.bootadb;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.UserManager;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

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
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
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
    static final String ACTION_SHOW_PAIRING_OVERLAY = "io.github.unfedorg.bootadb.ACTION_SHOW_PAIRING_OVERLAY";

    private static final String TAG = "BootAdbService";
    private static final String CHANNEL_ID = "boot_adb_channel";
    private static final int NOTIFICATION_ID = 1001;

    private static final long NETWORK_TIMEOUT_SEC = 60;
    static final String ADB_TLS_SERVICE_TYPE = "_adb-tls-connect._tcp";
    static final String ADB_PAIRING_SERVICE_TYPE = "_adb-tls-pairing._tcp";

    static final String FILE_ADB_KEY = "adbkey";
    static final String FILE_ADB_KEY_PUB = "adbkey.pub";
    static final String FILE_COMMANDS = "commands.txt";
    static final String FILE_LOG = "last_run.log";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private View overlayView;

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

        if (intent != null && ACTION_SHOW_PAIRING_OVERLAY.equals(intent.getAction())) {
            mainHandler.post(this::showPairingOverlay);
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

                // Allow system_server's AdbDebuggingManager to settle after DHCP/CONNECTED transition
                Thread.sleep(1000);

                int port = enableAndDiscoverAdbTlsPort(logBuf);
                if (port <= 0) {
                    appendLog(logBuf, "ERROR: Failed to discover " + ADB_TLS_SERVICE_TYPE + " port.");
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
        removePairingOverlay();
        mainHandler.removeCallbacksAndMessages(null);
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
            appendLog(logBuf, "Network already connected with IP (Wi-Fi/Ethernet).");
            return true;
        }

        appendLog(logBuf, "Waiting for Wi-Fi or Ethernet IP assignment (timeout: " + NETWORK_TIMEOUT_SEC + "s)...");
        CountDownLatch latch = new CountDownLatch(1);
        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                checkNetwork(network);
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                checkNetwork(network);
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                checkNetwork(network);
            }

            private void checkNetwork(Network network) {
                if (hasWifiOrEthernet(cm.getNetworkCapabilities(network))
                        && hasAssignedIp(cm.getLinkProperties(network))) {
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
                appendLog(logBuf, "Network connected with IP (Wi-Fi/Ethernet).");
                return true;
            }
            boolean connected = latch.await(NETWORK_TIMEOUT_SEC, TimeUnit.SECONDS);
            if (connected) {
                appendLog(logBuf, "Network connection and IP assignment established.");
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
        if (active != null
                && hasWifiOrEthernet(cm.getNetworkCapabilities(active))
                && hasAssignedIp(cm.getLinkProperties(active))) {
            return true;
        }
        for (Network net : cm.getAllNetworks()) {
            if (hasWifiOrEthernet(cm.getNetworkCapabilities(net))
                    && hasAssignedIp(cm.getLinkProperties(net))) {
                return true;
            }
        }
        return false;
    }

    private boolean hasWifiOrEthernet(NetworkCapabilities caps) {
        return caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
    }

    private boolean hasAssignedIp(LinkProperties lp) {
        if (lp == null) {
            return false;
        }
        for (LinkAddress addr : lp.getLinkAddresses()) {
            if (addr.getAddress() != null && !addr.getAddress().isLinkLocalAddress()) {
                return true;
            }
        }
        return false;
    }

    private int enableAndDiscoverAdbTlsPort(StringBuilder logBuf) throws InterruptedException {
        final int maxAttempts = 3;
        final long perAttemptTimeoutSec = 10;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (attempt > 1) {
                appendLog(logBuf, "Retrying wireless debugging toggle (attempt " + attempt + "/" + maxAttempts + ")...");
                try {
                    Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 0);
                } catch (SecurityException e) {
                    appendLog(logBuf, "ERROR: Missing WRITE_SECURE_SETTINGS permission: " + e.getMessage());
                    return -1;
                }
                Thread.sleep(500);
            }
            if (!enableWirelessDebugging(logBuf)) {
                return -1;
            }
            appendLog(logBuf, "Discovering mDNS service " + ADB_TLS_SERVICE_TYPE
                    + " (attempt " + attempt + "/" + maxAttempts + ", timeout: " + perAttemptTimeoutSec + "s)...");
            int port = discoverMdnsPort(this, ADB_TLS_SERVICE_TYPE, perAttemptTimeoutSec, logBuf);
            if (port > 0) {
                appendLog(logBuf, "Resolved ADB TLS port: " + port);
                return port;
            }
        }
        return -1;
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

    static int discoverMdnsPort(Context context, String serviceType, long timeoutSec, StringBuilder logBuf)
            throws InterruptedException {
        NsdManager nsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        if (nsdManager == null) {
            if (logBuf != null) {
                appendLog(logBuf, "ERROR: NsdManager unavailable.");
            }
            return -1;
        }

        CountDownLatch latch = new CountDownLatch(1);
        AtomicInteger resolvedPort = new AtomicInteger(-1);
        AtomicBoolean resolving = new AtomicBoolean(false);

        NsdManager.DiscoveryListener discoveryListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String st, int errorCode) {
                if (logBuf != null) {
                    appendLog(logBuf, "mDNS startDiscoveryFailed: " + errorCode);
                }
                latch.countDown();
            }

            @Override
            public void onStopDiscoveryFailed(String st, int errorCode) {
            }

            @Override
            public void onDiscoveryStarted(String st) {
            }

            @Override
            public void onDiscoveryStopped(String st) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (resolvedPort.get() > 0 || !resolving.compareAndSet(false, true)) {
                    return;
                }
                nsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                    @Override
                    public void onResolveFailed(NsdServiceInfo failedInfo, int errorCode) {
                        if (logBuf != null) {
                            appendLog(logBuf, "mDNS resolveFailed (" + failedInfo.getServiceName() + "): " + errorCode);
                        }
                        resolving.set(false);
                    }

                    @Override
                    public void onServiceResolved(NsdServiceInfo info) {
                        int port = info.getPort();
                        if (port > 0) {
                            resolvedPort.compareAndSet(-1, port);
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

        nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        try {
            latch.await(timeoutSec, TimeUnit.SECONDS);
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

        ensureConscryptProvider();

        LocalAdbConnectionManager adbManager = createConnectionManager(filesDir);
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

    private void showPairingOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            running.set(false);
            stopForegroundCompat();
            stopSelf();
            return;
        }
        removePairingOverlay();

        WindowManager wm = getSystemService(WindowManager.class);
        if (wm == null) {
            running.set(false);
            stopForegroundCompat();
            stopSelf();
            return;
        }

        int pad = Math.round(12 * getResources().getDisplayMetrics().density);
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setBackgroundColor(Color.parseColor("#E61A1A1A"));
        container.setPadding(pad, pad, pad, pad);

        TextView statusLabel = new TextView(this);
        statusLabel.setTextColor(Color.parseColor("#80CBC4"));
        statusLabel.setTextSize(13);
        container.addView(statusLabel);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        container.addView(row);

        EditText codeInput = new EditText(this);
        codeInput.setHint("6-digit pairing code");
        codeInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        codeInput.setTextColor(Color.WHITE);
        codeInput.setHintTextColor(Color.parseColor("#999999"));
        codeInput.setBackgroundColor(Color.parseColor("#333333"));
        codeInput.setPadding(pad, pad / 2, pad, pad / 2);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(codeInput, inputLp);

        Button pairBtn = new Button(this);
        pairBtn.setText("Pair");
        pairBtn.setAllCaps(false);
        row.addView(pairBtn);

        Button closeBtn = new Button(this);
        closeBtn.setText("Close");
        closeBtn.setAllCaps(false);
        row.addView(closeBtn);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN;

        overlayView = container;
        wm.addView(container, params);

        Runnable showIme = () -> {
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) {
                imm.showSoftInput(codeInput, InputMethodManager.SHOW_FORCED);
            }
        };

        Runnable makeFocusable = () -> {
            if (overlayView == null) {
                return;
            }
            params.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
            try {
                wm.updateViewLayout(container, params);
                statusLabel.setText("Input active! Enter pairing code from dialog below:");
                codeInput.requestFocus();
                mainHandler.postDelayed(showIme, 150);
            } catch (Exception ignored) {
            }
        };

        // Allow touch/mouse/D-pad center to focus and show keyboard
        container.setOnClickListener(v -> makeFocusable.run());
        codeInput.setOnClickListener(v -> {
            if ((params.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0) {
                makeFocusable.run();
            } else {
                codeInput.requestFocus();
                showIme.run();
            }
        });

        final int[] remaining = {15};
        Runnable countdown = new Runnable() {
            @Override
            public void run() {
                if (overlayView == null) {
                    return;
                }
                if (remaining[0] > 0) {
                    statusLabel.setText("Open 'Pair device with pairing code' now (input activates in "
                            + remaining[0] + "s)");
                    remaining[0]--;
                    mainHandler.postDelayed(this, 1000);
                } else {
                    makeFocusable.run();
                }
            }
        };
        mainHandler.post(countdown);

        pairBtn.setOnClickListener(v -> {
            String text = codeInput.getText().toString().trim();
            if (text.isEmpty()) {
                statusLabel.setText("Enter the 6-digit pairing code.");
                return;
            }
            statusLabel.setText("Pairing with 127.0.0.1...");
            pairBtn.setEnabled(false);
            executor.execute(() -> {
                String result = performPairingAndGrant(this, text);
                mainHandler.post(() -> {
                    pairBtn.setEnabled(true);
                    statusLabel.setText(result);
                    if (result.startsWith("Paired")) {
                        mainHandler.postDelayed(() -> {
                            removePairingOverlay();
                            running.set(false);
                            stopForegroundCompat();
                            stopSelf();
                        }, 2000);
                    }
                });
            });
        });

        closeBtn.setOnClickListener(v -> {
            removePairingOverlay();
            running.set(false);
            stopForegroundCompat();
            stopSelf();
        });
    }

    private void removePairingOverlay() {
        if (overlayView != null) {
            WindowManager wm = getSystemService(WindowManager.class);
            if (wm != null) {
                try {
                    wm.removeViewImmediate(overlayView);
                } catch (Exception ignored) {
                }
            }
            overlayView = null;
        }
    }

    static String performPairingAndGrant(Context context, String rawCode) {
        if (rawCode == null || rawCode.trim().isEmpty()) {
            return "Pairing failed: empty code.";
        }
        String code = rawCode.trim();

        File filesDir = context.getExternalFilesDir(null);
        if (filesDir == null) {
            return "Pairing failed: external files dir unavailable.";
        }

        try {
            ensureConscryptProvider();
            File keyFile = new File(filesDir, FILE_ADB_KEY);
            File pubFile = new File(filesDir, FILE_ADB_KEY_PUB);
            if (!keyFile.isFile() || !pubFile.isFile()) {
                generateAndSaveKeys(filesDir);
            }

            int pairingPort = discoverMdnsPort(context, ADB_PAIRING_SERVICE_TYPE, 10, null);
            if (pairingPort <= 0) {
                return "Pairing port not found via mDNS.";
            }

            try (LocalAdbConnectionManager adb = createConnectionManager(filesDir)) {
                if (!adb.pair("127.0.0.1", pairingPort, code)) {
                    return "Pairing returned false. Check pairing code.";
                }
            }

            StringBuilder msg = new StringBuilder("Paired with 127.0.0.1:" + pairingPort + ".");
            boolean granted = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                    == PackageManager.PERMISSION_GRANTED;
            if (!granted) {
                int connectPort = discoverMdnsPort(context, ADB_TLS_SERVICE_TYPE, 15, null);
                if (connectPort > 0) {
                    try (LocalAdbConnectionManager adb = createConnectionManager(filesDir)) {
                        if (adb.connect("127.0.0.1", connectPort)) {
                            try (AdbStream stream = adb.openStream(
                                    "shell:pm grant " + context.getPackageName()
                                            + " android.permission.WRITE_SECURE_SETTINGS")) {
                                readStreamOutput(stream);
                                msg.append(" Granted WRITE_SECURE_SETTINGS.");
                            }
                        }
                    }
                } else {
                    msg.append(" Connect port not found; grant WRITE_SECURE_SETTINGS manually.");
                }
            }
            return msg.toString();
        } catch (Exception e) {
            return "Pairing failed: " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    static void ensureConscryptProvider() {
        if (Security.getProvider("Conscrypt") == null) {
            Security.insertProviderAt(Conscrypt.newProvider(), 1);
        }
    }

    static LocalAdbConnectionManager createConnectionManager(File filesDir) throws Exception {
        File keyFile = new File(filesDir, FILE_ADB_KEY);
        File pubFile = new File(filesDir, FILE_ADB_KEY_PUB);
        PrivateKey privateKey = loadPrivateKey(keyFile);
        PublicKey publicKey = loadPublicKey(pubFile, privateKey);
        X509Certificate certificate = buildSelfSignedCertificate(privateKey, publicKey);
        return new LocalAdbConnectionManager(privateKey, certificate);
    }

    static void generateAndSaveKeys(File filesDir) throws Exception {
        KeyPairGenerator keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        KeyPair keyPair = keyGen.generateKeyPair();

        // Save PKCS#8 PEM private key (adbkey)
        String b64Priv = Base64.getMimeEncoder(64, new byte[]{'\n'})
                .encodeToString(keyPair.getPrivate().getEncoded());
        String pem = "-----BEGIN PRIVATE KEY-----\n" + b64Priv + "\n-----END PRIVATE KEY-----\n";
        writeTextFile(new File(filesDir, FILE_ADB_KEY), pem);

        // Save Android mincrypt public key (adbkey.pub)
        RSAPublicKey rsaPub = (RSAPublicKey) keyPair.getPublic();
        byte[] mincrypt = encodeMincryptPublicKey(rsaPub);
        String pubLine = Base64.getEncoder().encodeToString(mincrypt) + " bootadb@localhost\n";
        writeTextFile(new File(filesDir, FILE_ADB_KEY_PUB), pubLine);
    }

    private static byte[] encodeMincryptPublicKey(RSAPublicKey rsaPub) {
        final int modSizeBytes = 256;
        final int modSizeWords = modSizeBytes / 4; // 64
        BigInteger modulus = rsaPub.getModulus();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        int n0inv = r32.subtract(modulus.modInverse(r32)).intValue();

        BigInteger r = BigInteger.ONE.shiftLeft(modSizeBytes * 8);
        BigInteger rr = r.multiply(r).mod(modulus);

        byte[] modLe = toFixedLengthLittleEndian(modulus, modSizeBytes);
        byte[] rrLe = toFixedLengthLittleEndian(rr, modSizeBytes);
        int exponent = rsaPub.getPublicExponent().intValue();

        ByteBuffer buf = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(modSizeWords);
        buf.putInt(n0inv);
        buf.put(modLe);
        buf.put(rrLe);
        buf.putInt(exponent);
        return buf.array();
    }

    private static byte[] toFixedLengthLittleEndian(BigInteger value, int length) {
        byte[] raw = value.toByteArray();
        byte[] be = new byte[length];
        int copyLen = Math.min(raw.length, length);
        int srcOffset = raw.length > length ? raw.length - length : 0;
        int dstOffset = length - copyLen;
        System.arraycopy(raw, srcOffset, be, dstOffset, copyLen);
        return reverseBytes(be);
    }

    static void writeTextFile(File file, String content) throws IOException {
        if (file.exists() && !file.canWrite()) {
            // Files pushed via `adb push` are owned by `shell` (0644); unlink first so the app can recreate them.
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
        try (Writer writer = new OutputStreamWriter(new FileOutputStream(file, false), StandardCharsets.UTF_8)) {
            writer.write(content);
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

    static String readStreamOutput(AdbStream stream) throws IOException {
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

    static String readAllUtf8(InputStream in) throws IOException {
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

    static final class LocalAdbConnectionManager extends AbsAdbConnectionManager {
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
