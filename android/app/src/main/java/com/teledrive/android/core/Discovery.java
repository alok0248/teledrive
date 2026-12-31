package com.teledrive.android.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * LAN discovery for TeleDrive devices. Each device broadcasts a small UDP beacon
 * ("TELEDRIVE1|name|ftpPort|smbPort") every few seconds on port 21210 and listens for
 * beacons from other devices on the same network, so peers show up automatically with
 * their FTP/SMB ports.
 */
public class Discovery {

    public static final int PORT = 21210;
    private static final String MAGIC = "TELEDRIVE1|";

    public interface Listener {
        void onPeers(List<Peer> peers);
        void onLog(String message);
    }

    public static class Peer {
        public String name;
        public String host;
        public int ftpPort;
        public int smbPort;
        public long seen;
    }

    private final String deviceName;
    private final int ftpPort;
    private final int smbPort;
    private final Listener listener;
    private final Map<String, Peer> peers = Collections.synchronizedMap(new LinkedHashMap<String, Peer>());
    private final Object lock = new Object();
    private DatagramSocket socket;
    private volatile boolean running;
    private Thread rx, tx;

    public Discovery(String deviceName, int ftpPort, int smbPort, Listener listener) {
        this.deviceName = sanitize(deviceName == null || deviceName.trim().isEmpty() ? "Android" : deviceName.trim());
        this.ftpPort = ftpPort;
        this.smbPort = smbPort;
        this.listener = listener;
    }

    private static String sanitize(String s) {
        return s.replace('|', '_').replace('\n', ' ').replace('\r', ' ');
    }

    public void start() throws IOException {
        synchronized (lock) {
            if (running) return;
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.setBroadcast(true);
            socket.bind(new java.net.InetSocketAddress(PORT));
            running = true;
            rx = new Thread(this::receiveLoop, "td-discovery-rx");
            rx.setDaemon(true);
            rx.start();
            tx = new Thread(this::sendLoop, "td-discovery-tx");
            tx.setDaemon(true);
            tx.start();
        }
    }

    public void stop() {
        synchronized (lock) {
            running = false;
            if (socket != null) { try { socket.close(); } catch (Exception ignored) { } socket = null; }
        }
    }

    public boolean isRunning() {
        return running;
    }

    public List<Peer> peers() {
        synchronized (peers) {
            long now = System.currentTimeMillis();
            peers.values().removeIf(p -> now - p.seen > 30000);
            return new ArrayList<>(peers.values());
        }
    }

    private void sendLoop() {
        byte[] data = (MAGIC + deviceName + "|" + ftpPort + "|" + smbPort).getBytes(StandardCharsets.UTF_8);
        while (running) {
            try {
                sendTo(data, InetAddress.getByName("255.255.255.255"));
                for (InetAddress a : broadcastAddresses()) sendTo(data, a);
                sendTo(data, InetAddress.getByName("127.0.0.1"));
            } catch (Exception e) {
                if (listener != null) listener.onLog("Discovery send failed: " + e.getMessage());
            }
            sleep(4000);
        }
    }

    private void sendTo(byte[] data, InetAddress addr) {
        try {
            DatagramPacket p = new DatagramPacket(data, data.length, addr, PORT);
            if (socket != null) socket.send(p);
        } catch (Exception ignored) { }
    }

    private List<InetAddress> broadcastAddresses() {
        List<InetAddress> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface nif = ifs.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    InetAddress b = ia.getBroadcast();
                    if (b != null) out.add(b);
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    private void receiveLoop() {
        byte[] buf = new byte[1024];
        while (running) {
            try {
                DatagramSocket s = socket;
                if (s == null) break;
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                String text = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8);
                if (!text.startsWith(MAGIC)) continue;
                String[] parts = text.substring(MAGIC.length()).split("\\|");
                if (parts.length < 3) continue;
                String name = parts[0];
                if (name.equals(deviceName)) continue; // own beacon looped back
                Peer peer = new Peer();
                peer.name = name;
                peer.host = p.getAddress() != null ? p.getAddress().getHostAddress() : "";
                try { peer.ftpPort = Integer.parseInt(parts[1].trim()); } catch (Exception ignored) { }
                try { peer.smbPort = Integer.parseInt(parts[2].trim()); } catch (Exception ignored) { }
                peer.seen = System.currentTimeMillis();
                peers.put(peer.name + "@" + peer.host, peer);
                if (listener != null) listener.onPeers(peers());
            } catch (Exception e) {
                if (!running) break;
            }
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
