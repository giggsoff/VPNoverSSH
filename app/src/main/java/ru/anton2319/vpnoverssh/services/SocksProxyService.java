package ru.anton2319.vpnoverssh.services;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.IpPrefix;
import android.net.VpnService;
import android.os.AsyncTask;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.preference.PreferenceManager;

import ru.anton2319.vpnoverssh.MainActivity;
import ru.anton2319.vpnoverssh.R;

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import ru.anton2319.vpnoverssh.data.singleton.PortForward;
import ru.anton2319.vpnoverssh.data.singleton.SocksPersistent;
import ru.anton2319.vpnoverssh.data.singleton.StatusInfo;

public class SocksProxyService extends VpnService {

    private static final String TAG = "SocksProxyService";

    private static final String NOTIFICATION_CHANNEL_ID = "vpn_status";
    private static final int NOTIFICATION_ID = 1;
    public static final String ACTION_DISCONNECT = "ru.anton2319.vpnoverssh.action.DISCONNECT";
    // Broadcast sent when the tunnel state changes, so a visible UI can refresh.
    public static final String ACTION_STATUS_CHANGED = "ru.anton2319.vpnoverssh.action.STATUS_CHANGED";

    private ExecutorService executor = Executors.newSingleThreadExecutor();

    private Thread vpnThread;
    SharedPreferences sharedPreferences;

    // Guards onDestroy so the teardown sequence runs exactly once.
    private final AtomicBoolean tornDown = new AtomicBoolean(false);

    public Future<String> getDnsIp(SharedPreferences sharedPreferences) {
        return executor.submit(() -> {
            return sharedPreferences.getString("dns_resolver_ip", "1.1.1.1");
        });
    }

    private Future<Set<String>> getSelectedApps(SharedPreferences sharedPreferences) {
        return executor.submit(() -> {
            return sharedPreferences.getStringSet("included_apps", new HashSet<String>());
        });
    }

    private Future<Set<String>> getSelectedAppsFuture;

    Future<String> getDnsIpFuture;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Android may restart a START_STICKY service with a null intent (e.g.
        // after the process is killed in the background). Re-establishing the
        // tunnel here is pointless because the SSH forwarder it relies on is
        // gone, so bail out instead of creating a zombie VPN.
        if (intent == null) {
            Log.d(TAG, "Restarted with null intent, nothing to do");
            stopSelf();
            return START_NOT_STICKY;
        }
        // Disconnect requested from the notification action. Interrupting the
        // VPN thread runs the same teardown as the in-app disconnect button.
        if (ACTION_DISCONNECT.equals(intent.getAction())) {
            Log.d(TAG, "Disconnect requested from notification");
            StatusInfo.getInstance().setActive(false);
            Thread current = SocksPersistent.getInstance().getVpnThread();
            if (current != null) {
                current.interrupt();
            } else {
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this);
        // Optionally run as a foreground service. This keeps the process (and
        // thus the SSH service it shares the process with) from being killed
        // while the app is in the background, at the cost of a persistent
        // notification.
        if (sharedPreferences.getBoolean("foreground_service", true)) {
            startAsForeground();
        }
        getSelectedAppsFuture = getSelectedApps(sharedPreferences);
        getDnsIpFuture = getDnsIp(sharedPreferences);
        // Tear down any previous VPN thread before starting a new one, so a
        // double-start can never leave an untracked thread parked forever.
        Thread previous = SocksPersistent.getInstance().getVpnThread();
        if (previous != null) {
            previous.interrupt();
        }
        // Start the VPN thread
        vpnThread = newVpnThread();
        SocksPersistent.getInstance().setVpnThread(vpnThread);
        vpnThread.start();

        return START_STICKY;
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(getString(R.string.notification_channel_description));
            nm.createNotificationChannel(channel);
        }

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class), flags);

        Intent disconnectIntent = new Intent(this, SocksProxyService.class)
                .setAction(ACTION_DISCONNECT);
        PendingIntent disconnectPending = PendingIntent.getService(
                this, 1, disconnectIntent, flags);

        Notification notification = new NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(getString(R.string.notification_text))
                .setSmallIcon(R.drawable.vpn_key_fill0_wght400_grad0_opsz24)
                .setContentIntent(contentIntent)
                .addAction(R.drawable.baseline_delete_24,
                        getString(R.string.notification_disconnect), disconnectPending)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    @Override
    public void onRevoke() {
        StatusInfo.getInstance().setActive(false);
        Thread sshThread = PortForward.getInstance().getSshThread();
        if (sshThread != null) {
            sshThread.interrupt();
        }
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        // Teardown can be reached twice (the interrupted VPN thread calls
        // stopSelf(), and disconnect may stop the service directly). Make it
        // idempotent so the second pass doesn't double-close and kill us.
        if (!tornDown.compareAndSet(false, true)) {
            return;
        }
        Log.d(TAG, "Shutting down gracefully");
        StatusInfo.getInstance().setActive(false);
        // Notify a visible UI so it can flip its connect/disconnect button even
        // when the disconnect was triggered from the notification action.
        sendBroadcast(new Intent(ACTION_STATUS_CHANGED).setPackage(getPackageName()));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        // NOTE: we deliberately do NOT call engine.Engine.stop() here. The
        // bundled tun2socks closes the TUN fd internally with a raw close AND
        // wraps it in an os.File, so stopping the engine double-closes the fd;
        // once that fd number is recycled (e.g. by the graphics stack) the
        // second close corrupts an unrelated fd and crashes the process via
        // fdsan. Closing the ParcelFileDescriptor below tears down the TUN
        // interface the safe way; the engine's reads then fail and it idles.
        AsyncTask.execute(new Runnable() {
            @Override
            public void run() {
                Intent sshIntent = StatusInfo.getInstance().getSshIntent();
                if (sshIntent != null) {
                    stopService(sshIntent);
                }
            }
        });
        try {
            ParcelFileDescriptor pfd = SocksPersistent.getInstance().getVpnInterface();
            if (pfd != null) {
                pfd.close();
                SocksPersistent.getInstance().setVpnInterface(null);
            }
        } catch (Exception e) {
            e.printStackTrace();
            Log.d(TAG, "Failed to close the VPN interface");
        }
    }

    private void startVpn() throws IOException {
        try {
            // Get the FileDescriptor for the VPN interface
            ParcelFileDescriptor vpnInterface;
            Builder builder = new VpnService.Builder();
            builder.setMtu(1500).addAddress("26.26.26.1", 24);

            boolean udpMode = sharedPreferences.getBoolean("udp_mode", false);
            // DNS can only safely travel the tunnel when UDP is tunneled (DNS is
            // UDP). Otherwise the resolver IP must stay excluded so queries go
            // out directly.
            boolean dnsOverTunnel = udpMode && sharedPreferences.getBoolean("dns_over_tunnel", false);

            if (android.os.Build.VERSION.SDK_INT >= 33) {
                builder.addRoute(new IpPrefix(InetAddress.getByName("0.0.0.0"), 0));
                if (!dnsOverTunnel) {
                    builder.excludeRoute(new IpPrefix(InetAddress.getByName(getDnsIpFuture.get()), 32));
                }
            } else {
                ArrayList<Long> excludedIps = new ArrayList<>();
                if (!dnsOverTunnel) {
                    excludedIps.add(ipATON(getDnsIpFuture.get()));
                }
                addRoutesExcluding(builder, excludedIps);
            }
            if (getSelectedAppsFuture.get().isEmpty()) {
                builder.addDnsServer(getDnsIpFuture.get())
                        .addDisallowedApplication(getPackageName());
            }
            else {
                for (String packageName : getSelectedAppsFuture.get()) {
                    builder.addAllowedApplication(packageName);
                }
            }

            vpnInterface = builder.establish();

            SocksPersistent.getInstance().setVpnInterface(vpnInterface);

            String socksHostname = "127.0.0.1";
            int socksPort = Integer.parseInt(Optional.of(sharedPreferences.getString("forwarder_port", "1080")).orElse("1080"));

            // In UDP mode the local port is a gost relay forward (UDP-over-TCP);
            // otherwise it is the SSH dynamic SOCKS5 forward (TCP only).
            String proxyUrl = (udpMode ? "relay://" : "socks5://") + socksHostname + ":" + socksPort;

            // Initialize proxy
            engine.Key key = new engine.Key();
            key.setMark(0);
            key.setMTU(1500);
            key.setDevice("fd://" + vpnInterface.getFd());
            key.setInterface("");
            key.setLogLevel("warn");
            key.setProxy(proxyUrl);
            key.setRestAPI("");
            key.setTCPSendBufferSize("");
            key.setTCPReceiveBufferSize("");
            key.setTCPModerateReceiveBuffer(false);

            engine.Engine.insert(key);
            engine.Engine.start();

            // Park the thread until it is interrupted (the shutdown signal).
            // Sleeping rather than spinning keeps this off the CPU while the
            // tunnel is up; the engine runs on its own native threads.
            while (true) {
                Thread.sleep(Long.MAX_VALUE);
            }
        } catch (InterruptedException e) {
            Log.d(TAG, "Interruption signal received");
            Log.d(TAG, "Stopping service");
            onDestroy();
        } catch (Exception e) {
            Log.e(TAG, "VPN thread error: ", e);
            e.printStackTrace();
            stopSelf();
        }
    }

    private Thread newVpnThread() {
        return new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    startVpn();
                } catch (IOException e) {
                    Log.d(TAG, "Failed to release system resources! This behaviour may lead to memory leaks!");
                } finally {
                    stopSelf();
                }
            }
        });
    }

    public static void addRoutesExcluding(Builder builder, ArrayList<Long> excludedIpsAton) {
        Collections.sort(excludedIpsAton);
        // bypass local subnet
        long currentAddress = ipATON("0.0.0.0");
        long endAddress = ipATON("126.255.255.255");

        while(currentAddress <= endAddress) {
            int mask = getMaximumMask(currentAddress, excludedIpsAton.isEmpty() ? endAddress : excludedIpsAton.get(0));
            long resultingAddress = currentAddress + subnetSize(mask);
            if(excludedIpsAton.contains(currentAddress)) {
                Log.d(TAG, "Excluding: "+ipNTOA(currentAddress)+"/"+mask);
                excludedIpsAton.remove(0);
            }
            else {
                Log.v(TAG, "Adding: "+ipNTOA(currentAddress)+"/"+mask);
                builder.addRoute(ipNTOA(currentAddress), mask);
            }
            currentAddress = resultingAddress;
        }

        // bypass multicast
        currentAddress = ipATON("128.0.0.0");
        endAddress = ipATON("223.255.255.255");


        while(currentAddress <= endAddress) {
            int mask = getMaximumMask(currentAddress, excludedIpsAton.isEmpty() ? endAddress : excludedIpsAton.get(0));
            long resultingAddress = currentAddress + subnetSize(mask);
            if(excludedIpsAton.contains(currentAddress)) {
                Log.d(TAG, "Excluding: "+ipNTOA(currentAddress)+"/"+mask);
                excludedIpsAton.remove(0);
            }
            else {
                Log.v(TAG, "Adding: "+ipNTOA(currentAddress)+"/"+mask);
                builder.addRoute(ipNTOA(currentAddress), mask);
            }
            currentAddress = resultingAddress;
        }

        // all other addresses
        currentAddress = ipATON("240.0.0.0");
        endAddress = ipATON("255.255.255.255");


        while(currentAddress <= endAddress) {
            int mask = getMaximumMask(currentAddress, excludedIpsAton.isEmpty() ? endAddress : excludedIpsAton.get(0));
            long resultingAddress = currentAddress + subnetSize(mask);
            if(excludedIpsAton.contains(currentAddress)) {
                Log.d(TAG, "Excluding: "+ipNTOA(currentAddress)+"/"+mask);
                excludedIpsAton.remove(0);
            }
            else {
                Log.v(TAG, "Adding: "+ipNTOA(currentAddress)+"/"+mask);
                builder.addRoute(ipNTOA(currentAddress), mask);
            }
            currentAddress = resultingAddress;
        }
    }

    public static int getMaximumMask(long startingAddress, long maximumAddress) {
        int subnetMask = 32;
        final byte[] octets = intToByteArrayBigEndian((int) startingAddress);

        while (subnetMask > 0) {
            long subnetSize = subnetSize(subnetMask - 1);
            long nextResultingAddress = startingAddress + subnetSize;

            if (nextResultingAddress > maximumAddress) {
                break;
            } else {
                subnetMask--;
            }
        }

        while (subnetMask < 32) {
            byte[] copyOctets = new byte[octets.length];
            System.arraycopy(octets, 0, copyOctets, 0, octets.length);
            if (maskValid(subnetMask, copyOctets)) {
                break;
            } else {
                subnetMask++;
            }
        }
        return subnetMask;
    }

    public static boolean maskValid(int subnetMask, byte[] octets) {
        int offset = subnetMask / 8;
        if (offset < octets.length) {
            for (octets[offset] <<= subnetMask % 8; offset < octets.length; ++offset) {
                if (octets[offset] != 0) {
                    return false;
                }
            }
            return true;
        }
        return true;
    }

    public static long subnetSize(long subnetMask) {
        return (long) Math.pow(2, 32 - subnetMask);
    }

    public static long ipATON(String ip) {
        String[] addrArray = ip.split("\\.");
        long num = 0;
        for (int i = 0; i < addrArray.length; i++)
        {
            int power = 3 - i;
            num += ((Integer.parseInt(addrArray[i]) % 256 * Math.pow(256, power)));
        }
        return num;
    }

    public static String ipNTOA(long binaryIp) {
        StringBuilder dottedDecimal = new StringBuilder();
        for (int i = 3; i >= 0; i--) {
            long octet = (binaryIp >> (i * 8)) & 0xFF;
            dottedDecimal.append(octet);
            if (i > 0) {
                dottedDecimal.append(".");
            }
        }
        return dottedDecimal.toString();
    }

    public static byte[] intToByteArrayBigEndian(int value) {
        byte[] bytes = new byte[4];
        bytes[0] = (byte) (value >> 24);
        bytes[1] = (byte) (value >> 16);
        bytes[2] = (byte) (value >> 8);
        bytes[3] = (byte) value;
        return bytes;
    }
}