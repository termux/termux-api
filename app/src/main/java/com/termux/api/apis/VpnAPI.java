package com.termux.api.apis;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.JsonWriter;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.termux.api.R;
import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.PendingIntentUtils;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * System-wide VPN whose packets are read and written by a command in Termux.
 *
 * <p>{@code start} establishes the VPN and sends its file descriptor to the termux-api client
 * over the result socket. Termux:API keeps no copy, so the command holding the descriptor owns
 * the VPN: Android takes the VPN down when the last copy is closed, which happens when that
 * command exits.
 *
 * <p>{@code status} lists VPN networks. It never calls {@link VpnService#prepare(Context)}: for an
 * app the user has already consented to, that call makes it the active VPN app and tears down
 * another app's VPN.
 */
public class VpnAPI {

    private static final String LOG_TAG = "VpnAPI";

    static final String ACTION_START = "start";
    static final String ACTION_STATUS = "status";

    private static final String EXTRA_CONSENT_ASKED =
        TermuxConstants.TERMUX_API_PACKAGE_NAME + ".vpn.consent_asked";

    /** How long the user has to answer Android's VPN consent dialog. */
    private static final long CONSENT_TIMEOUT_SECONDS = 120;

    /**
     * How long the consent dialog may take to appear before it is also offered as a
     * notification. A slower device can exceed it (four seconds was seen on a loaded emulator);
     * then both show, and the notification is withdrawn as soon as the request is answered.
     */
    private static final long CONSENT_DIALOG_GRACE_SECONDS = 3;

    /**
     * When the dialog has not appeared by then and notifications are off, the user has no way
     * to answer, so the request fails at once instead of after the full consent timeout.
     */
    private static final long CONSENT_UNREACHABLE_SECONDS = 10;

    /**
     * How long an established VPN may wait for the client to take its descriptor. If the client
     * has gone, the descriptor is closed after this, which takes the VPN down again.
     */
    private static final long HANDOVER_TIMEOUT_SECONDS = 30;

    public static void onReceive(TermuxApiReceiver apiReceiver, Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        String action = intent.getAction();
        if (ACTION_STATUS.equals(action)) {
            ResultReturner.returnData(apiReceiver, intent, new ResultReturner.ResultJsonWriter() {
                @Override
                public void writeJson(JsonWriter out) throws Exception {
                    writeStatus(context, out);
                }
            });
            return;
        }
        if (!ACTION_START.equals(action)) {
            ResultReturner.returnData(apiReceiver, intent, out ->
                out.println("ERROR: Unknown action \"" + action + "\", expected start or status"));
            return;
        }

        Intent serviceIntent = new Intent(context, VpnAPIService.class).setAction(ACTION_START);
        Bundle extras = intent.getExtras();
        if (extras != null) serviceIntent.putExtras(extras);
        context.startService(serviceIntent);
    }

    /**
     * getAllNetworks() is deprecated because it gives no change notifications and invites
     * polling. This is a one-shot query, the case it still serves; the callback replacement
     * would need a timing window to decide when the list is complete.
     */
    @SuppressWarnings("deprecation")
    private static void writeStatus(Context context, JsonWriter out) throws IOException {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        out.beginObject();
        out.name("vpns").beginArray();
        for (Network network : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
            writeVpnNetwork(out, caps, cm.getLinkProperties(network));
        }
        out.endArray();
        out.endObject();
    }

    private static void writeVpnNetwork(JsonWriter out, NetworkCapabilities caps,
                                        @Nullable LinkProperties lp) throws IOException {
        out.beginObject();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // getOwnerUid() is API 30. The owner UID is only revealed to the VPN's own app, so
            // this is true only for ours.
            out.name("owned_by_termux").value(caps.getOwnerUid() == Process.myUid());
        }
        if (lp != null) {
            out.name("interface").value(lp.getInterfaceName());
            out.name("addresses").beginArray();
            for (LinkAddress address : lp.getLinkAddresses()) out.value(address.toString());
            out.endArray();
            out.name("dns").beginArray();
            for (InetAddress dns : lp.getDnsServers()) out.value(dns.getHostAddress());
            out.endArray();
        }
        out.endObject();
    }



    public static class VpnAPIService extends VpnService {

        private static final String LOG_TAG = "VpnAPIService";

        /** Result sockets of start requests whose consent dialog is still open. */
        private static final ConcurrentHashMap<String, VpnAPIService> AWAITING_CONSENT =
            new ConcurrentHashMap<>();

        /** Of those, the ones whose consent activity has reached the screen. */
        private static final Set<String> CONSENT_SHOWN = ConcurrentHashMap.newKeySet();

        /** Requests that were answered or timed out recently, so a late answer is ignored. */
        private static final Set<String> CONSENT_ANSWERED = ConcurrentHashMap.newKeySet();

        /**
         * The start request whose command holds the current VPN device. termux-vpn execs the
         * command in the process that sent the request, so the request's API server pid is the
         * command's pid.
         */
        private static final VpnOwnership<Intent> OWNERSHIP = new VpnOwnership<>();

        /** android.os.Process has no constant for it. */
        private static final int SIGTERM = 15;

        private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();

        /** Start requests not finished yet: the service stops only when the last one finishes. */
        private final StartRequests requests = new StartRequests();

        /** Process-lifetime deadlines for handovers and completed consent records. */
        private static final ScheduledExecutorService HANDOVER_TIMEOUTS =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "VpnHandoverTimeout");
                thread.setDaemon(true);
                return thread;
            });

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            requests.started(startId);
            if (intent == null || !ACTION_START.equals(intent.getAction())) {
                // Started by the system, for example as the always-on VPN. There is no Termux
                // command to hand a device to, so there is nothing to establish.
                Logger.logInfo(LOG_TAG, "Ignoring a start without a termux-vpn request");
                finishRequest();
                return START_NOT_STICKY;
            }
            executor.execute(() -> handleStart(intent));
            return START_NOT_STICKY;
        }

        /** A start request is done, whichever way it ended. */
        private void finishRequest() {
            int stopId = requests.finished();
            if (stopId != StartRequests.KEEP_RUNNING) stopSelf(stopId);
        }

        /**
         * The user disconnected or forgot the VPN, or another app took the VPN slot. Android
         * tears the interface down but the command still holds a descriptor that will never see
         * another packet, and nothing else tells it; ask it to stop.
         */
        @Override
        public void onRevoke() {
            Logger.logInfo(LOG_TAG, "VPN revoked by the system");
            stopOwner(OWNERSHIP.revoked(), "the VPN was revoked");
            // Not super.onRevoke(): it is stopSelf(), which would stop the service under a
            // start request still in progress; the service stops after its last request.
        }

        @Override
        public void onDestroy() {
            // Pending consent timeouts still run after shutdown(); devices waiting for their
            // client are closed by HANDOVER_TIMEOUTS.
            executor.shutdown();
            super.onDestroy();
        }

        private void handleStart(Intent intent) {
            String requestId = intent.getStringExtra(ResultReturner.SOCKET_OUTPUT_EXTRA);
            if (requestId == null || requestId.isEmpty()) {
                Logger.logError(LOG_TAG, "Start request without a result socket");
                finishRequest();
                return;
            }

            boolean consentAsked = intent.getBooleanExtra(EXTRA_CONSENT_ASKED, false);
            if (consentAsked && !claimConsent(intent, requestId, true)) {
                finishRequest();
                return;
            }

            // Everything that can fail is checked before Android is asked for anything: for an
            // app the user has already consented to, prepare() makes it the active VPN app and
            // tears down another app's VPN, which a request that then fails must not do.
            VpnRequest request;
            VpnService.Builder builder;
            try {
                request = VpnRequest.fromIntent(intent);
                builder = request.applyTo(new Builder(), getPackageManager(), getPackageName());
            } catch (IllegalArgumentException | IllegalStateException e) {
                replyError(intent, e.getMessage());
                finishRequest();
                return;
            }
            // The client may have exited, also while a consent dialog was open. Establishing
            // anyway would cut every app off until the handover timeout closes the device.
            if (Boolean.FALSE.equals(ResultReturner.isApiServerAlive(intent, false))) {
                Logger.logInfo(LOG_TAG, "Client exited before the VPN was established; not establishing");
                finishRequest();
                return;
            }

            if (VpnService.prepare(this) != null) {
                if (consentAsked) {
                    replyError(intent, "VPN permission was not granted");
                    finishRequest();
                } else {
                    askForConsent(intent, requestId);
                }
                return;
            }

            try {
                establishAndHandOver(intent, request, builder);
            } catch (IllegalArgumentException | IllegalStateException e) {
                replyError(intent, e.getMessage());
            }
            finishRequest();
        }

        /**
         * Open the consent dialog directly; Android allows that only while a Termux window is
         * visible and otherwise refuses silently. If the dialog has not appeared after a short
         * grace period, offer it through a notification instead.
         */
        private void askForConsent(Intent intent, String requestId) {
            boolean registered;
            synchronized (AWAITING_CONSENT) {
                registered = !CONSENT_ANSWERED.contains(requestId)
                    && AWAITING_CONSENT.putIfAbsent(requestId, this) == null;
            }
            if (!registered) {
                finishRequest();
                return;
            }
            long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(CONSENT_TIMEOUT_SECONDS);
            Intent consent = new Intent(this, VpnConsentActivity.class)
                .putExtras(intent)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                startActivity(consent);
            } catch (RuntimeException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Cannot open the VPN consent dialog directly", e);
            }
            executor.schedule(() -> offerNotification(intent, requestId, consent, deadline),
                CONSENT_DIALOG_GRACE_SECONDS, TimeUnit.SECONDS);
            executor.schedule(() -> {
                if (claimConsent(intent, requestId, false)) {
                    replyError(intent, consentTimeoutMessage());
                    finishRequest();
                }
            }, CONSENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        private void offerNotification(Intent intent, String requestId, Intent consent, long deadline) {
            if (AWAITING_CONSENT.get(requestId) != this || CONSENT_SHOWN.contains(requestId)) return;
            if (VpnConsentNotification.areEnabled(this)) {
                Logger.logInfo(LOG_TAG, "VPN consent dialog was not allowed to open; offering a notification");
                VpnConsentNotification.post(this, requestId, consent,
                    Math.max(0, deadline - System.currentTimeMillis()));
                return;
            }
            // Neither the dialog nor a notification can reach the user, so waiting out the full
            // timeout would only delay the error. Allow a slow dialog a little longer first.
            executor.schedule(() -> {
                if (!CONSENT_SHOWN.contains(requestId) && claimConsent(intent, requestId, false)) {
                    replyError(intent, "VPN permission is needed, but Android only shows the" +
                        " permission dialog while Termux is on screen and Termux:API notifications" +
                        " are turned off: open Termux and run the command again, or allow" +
                        " notifications for Termux:API");
                    finishRequest();
                }
            }, CONSENT_UNREACHABLE_SECONDS - CONSENT_DIALOG_GRACE_SECONDS, TimeUnit.SECONDS);
        }

        /** Whether this process already answered or timed out the request. */
        static boolean consentAnswered(@Nullable String requestId) {
            return requestId != null && CONSENT_ANSWERED.contains(requestId);
        }

        /** Called by the consent activity once it is on screen for a request. */
        static void markConsentShown(@Nullable String requestId) {
            synchronized (AWAITING_CONSENT) {
                if (requestId != null && AWAITING_CONSENT.containsKey(requestId))
                    CONSENT_SHOWN.add(requestId);
            }
        }

        /** Claim one consent outcome. A returned activity also has its own service start. */
        private boolean claimConsent(Intent intent, String requestId, boolean answer) {
            VpnAPIService original;
            synchronized (AWAITING_CONSENT) {
                if (!answer && AWAITING_CONSENT.get(requestId) != this) return false;
                if (!CONSENT_ANSWERED.add(requestId)) return false;
                original = AWAITING_CONSENT.remove(requestId);
                CONSENT_SHOWN.remove(requestId);
            }
            HANDOVER_TIMEOUTS.schedule(() -> CONSENT_ANSWERED.remove(requestId),
                CONSENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            VpnConsentNotification.cancel(this, requestId);

            if (original != null) {
                // A timeout replies and finishes its own start in its caller.
                if (answer) original.finishRequest();
                return true;
            }
            // An activity can return after process death, with no pending entry.
            boolean clientWaiting = Boolean.TRUE.equals(ResultReturner.isApiServerAlive(intent, false));
            Logger.logInfo(LOG_TAG, clientWaiting
                ? "VPN consent answered for a request this process lost track of; its client still waits"
                : "VPN consent answered after the client stopped waiting");
            return clientWaiting;
        }

        private String consentTimeoutMessage() {
            if (VpnConsentNotification.areEnabled(this))
                return "Timed out waiting for VPN permission: approve it in the dialog or in the" +
                    " Termux:API notification";
            return "Timed out waiting for VPN permission: open Termux and run the command again, or" +
                " turn on Termux:API notifications to approve it while Termux is in the background";
        }

        private void establishAndHandOver(Intent intent, VpnRequest request, VpnService.Builder builder) {
            // onRevoke() can run on another thread, also between establish() and the record
            // of the new interface; the interface it revoked must not be handed over.
            long revocations = OWNERSHIP.revocations();
            ParcelFileDescriptor tun = builder.establish();
            if (tun == null)
                throw new IllegalStateException("Android refused to establish the VPN (permission revoked?)");
            // establish() replaced any earlier interface of ours: its command lost the VPN now.
            VpnOwnership.Established<Intent> established = OWNERSHIP.established(revocations);
            if (established == null) {
                closeQuietly(tun);
                throw new IllegalStateException("The VPN was revoked while it was being established");
            }
            Logger.logInfo(LOG_TAG, "VPN established: addresses=" + request.addresses +
                " routes=" + request.routes + " dns=" + request.dnsServers + " mtu=" + request.mtu);
            stopOwner(established.displaced, "a new VPN replaced it");
            handOver(intent, tun, established.generation);
        }

        /**
         * Send {@code tun} to the client. Exactly one of the result writer and the timeout takes
         * it: the writer sends it (sendFd() closes our copy once sent), the timeout closes it.
         * Results are written on their own threads, so a later start can establish, or the
         * system revoke, before this handover completes; the command is then stopped instead of
         * becoming the owner.
         */
        private void handOver(Intent intent, ParcelFileDescriptor tun, long generation) {
            AtomicReference<ParcelFileDescriptor> pending = new AtomicReference<>(tun);
            ResultReturner.returnData(this, intent, new ResultReturner.WithAncillaryFd() {
                @Override
                public void writeResult(PrintWriter out) {
                    ParcelFileDescriptor fd = pending.getAndSet(null);
                    if (fd == null) {
                        out.println("ERROR: Timed out handing over the VPN device");
                        return;
                    }
                    sendFd(out, fd.detachFd());
                    // PrintWriter records a failed write instead of throwing: the client did not
                    // get the device (the writer closes our copy), so it owns nothing.
                    if (out.checkError()) {
                        Logger.logError(LOG_TAG, "Could not send the VPN device to the client");
                        return;
                    }
                    if (!OWNERSHIP.handedOver(generation, intent))
                        stopOwner(intent, "its VPN was replaced or revoked before the handover completed");
                }
            });
            // Not on the service's executor: onDestroy() may shut that down first, and a timeout
            // that cannot be scheduled would leave the device to the garbage collector.
            HANDOVER_TIMEOUTS.schedule(() -> closePending(pending), HANDOVER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        /**
         * Send SIGTERM to the command of {@code owner} if that process is still alive: its pid
         * and start time are checked just before the signal, so only a pid recycled in between
         * could be signalled instead.
         */
        private static void stopOwner(@Nullable Intent owner, String reason) {
            if (owner == null || !Boolean.TRUE.equals(ResultReturner.isApiServerAlive(owner, false)))
                return;
            int pid = owner.getIntExtra(ResultReturner.API_SERVER_PID_EXTRA, -1);
            Logger.logInfo(LOG_TAG, "Stopping VPN command pid " + pid + ": " + reason);
            Process.sendSignal(pid, SIGTERM);
        }

        private static void closePending(AtomicReference<ParcelFileDescriptor> pending) {
            ParcelFileDescriptor fd = pending.getAndSet(null);
            if (fd == null) return;
            Logger.logError(LOG_TAG, "The client never took the VPN device; closing it");
            closeQuietly(fd);
        }

        private static void closeQuietly(ParcelFileDescriptor fd) {
            try {
                fd.close();
            } catch (IOException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to close the VPN device", e);
            }
        }

        private void replyError(Intent intent, String message) {
            Logger.logError(LOG_TAG, message);
            ResultReturner.returnData(this, intent, out -> out.println("ERROR: " + message));
        }

    }



    /**
     * Shows Android's VPN consent dialog, which must be started for result from an activity
     * (it identifies the app through the calling package), then hands the request back to
     * {@link VpnAPIService} whatever the answer: the service checks the consent itself.
     */
    public static class VpnConsentActivity extends Activity {

        private static final String LOG_TAG = "VpnConsentActivity";
        private static final int REQUEST_VPN_CONSENT = 1;

        @Override
        protected void onCreate(@Nullable Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            // Recreated while the dialog is open: its result still arrives in onActivityResult().
            if (savedInstanceState != null) return;
            String requestId = getIntent().getStringExtra(ResultReturner.SOCKET_OUTPUT_EXTRA);
            // The other way of answering (dialog or notification) already did: nothing to ask.
            if (VpnAPIService.consentAnswered(requestId)) {
                finish();
                return;
            }
            VpnAPIService.markConsentShown(requestId);

            // A dialog or notification answered late: if the client has gone, the service drops
            // the request, and prepare() must not run for it, since with consent given it makes
            // Termux:API the active VPN app and tears down another app's VPN.
            if (Boolean.FALSE.equals(ResultReturner.isApiServerAlive(getIntent(), false))) {
                returnToService();
                return;
            }
            Intent consent = VpnService.prepare(this);
            if (consent == null) {
                returnToService();
                return;
            }
            try {
                startActivityForResult(consent, REQUEST_VPN_CONSENT);
            } catch (ActivityNotFoundException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "No VPN consent dialog on this device", e);
                returnToService();
            }
        }

        @Override
        protected void onActivityResult(int requestCode, int resultCode, Intent data) {
            super.onActivityResult(requestCode, resultCode, data);
            if (requestCode == REQUEST_VPN_CONSENT) returnToService();
        }

        private void returnToService() {
            Intent service = new Intent(this, VpnAPIService.class)
                .setAction(ACTION_START)
                .putExtras(getIntent())
                .putExtra(EXTRA_CONSENT_ASKED, true);
            startService(service);
            finish();
        }

    }



    /**
     * The interface a {@code termux-vpn} start request asks for, read from the API intent's extras.
     * Validation of addresses is left to {@link VpnService.Builder}, which accepts numeric
     * addresses only and throws {@link IllegalArgumentException} for anything else.
     */
    static final class VpnRequest {

        static final List<String> DEFAULT_ADDRESSES = Collections.unmodifiableList(
            Arrays.asList("172.19.0.1/30", "fdfe:dcba:9876::1/126"));
        /** IPv4 and IPv6 both, so that no app traffic leaves outside the VPN by default. */
        static final List<String> DEFAULT_ROUTES = Collections.unmodifiableList(
            Arrays.asList("0.0.0.0/0", "::/0"));
        static final int DEFAULT_MTU = 1500;
        static final String DEFAULT_SESSION = "Termux";

        private static final int MIN_MTU = 576;
        private static final int MAX_MTU = 65535;
        /** RFC 8200: Linux disables IPv6 on an interface with a smaller MTU. */
        static final int MIN_IPV6_MTU = 1280;

        final List<String> addresses;
        final List<String> routes;
        final List<String> dnsServers;
        final List<String> allowedPackages;
        final List<String> disallowedPackages;
        final int mtu;
        final boolean blocking;
        final String session;

        private VpnRequest(List<String> addresses, List<String> routes, List<String> dnsServers,
                           List<String> allowedPackages, List<String> disallowedPackages,
                           int mtu, boolean blocking, String session) {
            this.addresses = Collections.unmodifiableList(addresses);
            this.routes = Collections.unmodifiableList(routes);
            this.dnsServers = Collections.unmodifiableList(dnsServers);
            this.allowedPackages = Collections.unmodifiableList(allowedPackages);
            this.disallowedPackages = Collections.unmodifiableList(disallowedPackages);
            this.mtu = mtu;
            this.blocking = blocking;
            this.session = session;
        }

        /**
         * DNS servers are only set when the request names them. Without any, Android resolves for the
         * VPN's apps on the current underlying network, outside the VPN, and so keeps working when the
         * phone moves between networks. A copy of the start network's servers would go stale on the
         * next network. A forwarder that should see DNS names a server it answers itself.
         *
         * @throws IllegalArgumentException for an MTU out of range, an MTU too small for IPv6
         * addresses or routes, allow and disallow lists together, or an empty value in a list.
         */
        @NonNull
        static VpnRequest fromIntent(@NonNull Intent intent) {
            int mtu = intent.getIntExtra("mtu", DEFAULT_MTU);
            if (mtu < MIN_MTU || mtu > MAX_MTU)
                throw new IllegalArgumentException("MTU " + mtu + " is outside " + MIN_MTU + "-" + MAX_MTU);

            List<String> allowed = listExtra(intent, "allow", Collections.emptyList());
            List<String> disallowed = listExtra(intent, "disallow", Collections.emptyList());
            if (!allowed.isEmpty() && !disallowed.isEmpty())
                throw new IllegalArgumentException("Allowed and excluded apps cannot be combined");

            List<String> addresses = listExtra(intent, "addresses", DEFAULT_ADDRESSES);
            List<String> routes = listExtra(intent, "routes", DEFAULT_ROUTES);
            checkIpv6Mtu(mtu, addresses, routes);

            String session = intent.getStringExtra("session");
            return new VpnRequest(
                addresses,
                routes,
                listExtra(intent, "dns", Collections.emptyList()),
                allowed, disallowed, mtu,
                intent.getBooleanExtra("blocking", false),
                session == null || session.isEmpty() ? DEFAULT_SESSION : session);
        }

        /**
         * The kernel refuses IPv6 addresses on an interface whose MTU is below {@link #MIN_IPV6_MTU},
         * and establishing would fail with a bare "Cannot set address". Say why instead.
         *
         * @throws IllegalArgumentException if {@code mtu} is too small and any address or route is IPv6.
         */
        static void checkIpv6Mtu(int mtu, @NonNull List<String> addresses, @NonNull List<String> routes) {
            if (mtu >= MIN_IPV6_MTU) return;
            for (List<String> list : Arrays.asList(addresses, routes)) {
                for (String cidr : list) {
                    if (cidr.contains(":"))
                        throw new IllegalArgumentException("MTU " + mtu + " is below " + MIN_IPV6_MTU +
                            ", the minimum for IPv6 (" + cidr + "): use a larger MTU, or IPv4 addresses" +
                            " and routes only");
                }
            }
        }

        /**
         * Apply this request to {@code builder}. Unless an allow list is given, {@code ownPackage}
         * is excluded: every app sharing Termux's UID (Termux, Termux:API and the other plugins)
         * then talks to the network directly, so the command reading the VPN can reach it.
         *
         * @throws IllegalArgumentException for a malformed address, route or DNS server, or an unknown package.
         */
        @NonNull
        VpnService.Builder applyTo(@NonNull VpnService.Builder builder, @NonNull PackageManager packageManager,
                                   @NonNull String ownPackage) {
            builder.setSession(session).setMtu(mtu).setBlocking(blocking);
            for (String address : addresses) {
                Cidr cidr = Cidr.parse(address);
                builder.addAddress(cidr.address, cidr.prefixLength);
            }
            for (String route : routes) {
                Cidr cidr = Cidr.parse(route);
                builder.addRoute(cidr.address, cidr.prefixLength);
            }
            for (String dnsServer : dnsServers) {
                builder.addDnsServer(dnsServer);
            }
            applyApps(builder, packageManager, ownPackage);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Otherwise Android reports every app's network as metered while the VPN is up.
                builder.setMetered(false);
            }
            return builder;
        }

        private void applyApps(VpnService.Builder builder, PackageManager packageManager, String ownPackage) {
            try {
                if (!allowedPackages.isEmpty()) {
                    for (String pkg : allowedPackages) {
                        requireInstalled(packageManager, pkg);
                        builder.addAllowedApplication(pkg);
                    }
                    return;
                }
                builder.addDisallowedApplication(ownPackage);
                for (String pkg : disallowedPackages) {
                    requireInstalled(packageManager, pkg);
                    builder.addDisallowedApplication(pkg);
                }
            } catch (PackageManager.NameNotFoundException e) {
                throw new IllegalArgumentException("Unknown package: " + e.getMessage());
            }
        }

        /**
         * The Builder is documented to throw for an unknown package but, verified on Android 16,
         * accepts it silently and drops it, which would turn a typo in an allow list into an app
         * left outside the VPN without notice.
         */
        private static void requireInstalled(PackageManager packageManager, String pkg)
            throws PackageManager.NameNotFoundException {
            packageManager.getApplicationInfo(pkg, 0);
        }

        /** A string array extra; a plain string extra is split on commas. */
        private static List<String> listExtra(Intent intent, String name, List<String> fallback) {
            Bundle extras = intent.getExtras();
            boolean present = extras != null && extras.containsKey(name);
            String[] values = intent.getStringArrayExtra(name);
            if (values == null) {
                String value = intent.getStringExtra(name);
                values = value == null ? null : value.split(",", -1);
            }
            return parseList(name, present, values, fallback);
        }

        /**
         * The trimmed {@code values} of list extra {@code name}, or {@code fallback} if the extra is
         * absent.
         *
         * @param present whether the request has the extra at all.
         * @param values its value as a string array (a string is split on commas), or null if it
         * is neither.
         * @throws IllegalArgumentException for an extra that is present but not a string or string
         * array, or a list with an empty or blank value, which includes a list with nothing in it.
         * Taking either for an absent list would turn it into the default: an allow list would put
         * every app in the VPN.
         */
        @NonNull
        static List<String> parseList(@NonNull String name, boolean present, @Nullable String[] values,
                                      @NonNull List<String> fallback) {
            if (!present) return new ArrayList<>(fallback);
            if (values == null)
                throw new IllegalArgumentException("The \"" + name + "\" list must be a string or a string array");
            if (values.length == 0)
                throw new IllegalArgumentException("Empty \"" + name + "\" list");

            List<String> result = new ArrayList<>();
            for (String value : values) {
                String trimmed = value == null ? "" : value.trim();
                if (trimmed.isEmpty())
                    throw new IllegalArgumentException("Empty value in the \"" + name + "\" list");
                result.add(trimmed);
            }
            return result;
        }

        /** "address/prefix"; a bare address is a host route (/32 or /128). */
        static final class Cidr {
            final String address;
            final int prefixLength;

            private Cidr(String address, int prefixLength) {
                this.address = address;
                this.prefixLength = prefixLength;
            }

            static Cidr parse(String value) {
                int slash = value.indexOf('/');
                String address = slash < 0 ? value : value.substring(0, slash);
                int maxPrefix = address.contains(":") ? 128 : 32;
                if (slash < 0) return new Cidr(address, maxPrefix);

                int prefix;
                try {
                    prefix = Integer.parseInt(value.substring(slash + 1));
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Bad prefix length in \"" + value + "\"");
                }
                if (prefix < 0 || prefix > maxPrefix)
                    throw new IllegalArgumentException("Prefix length out of range in \"" + value + "\"");
                return new Cidr(address, prefix);
            }
        }

    }



    /**
     * Which command owns the VPN, across overlapping start requests and revocation.
     *
     * <p>Each {@code establish()} replaces any earlier interface of this app at once, so the command
     * holding the earlier descriptor loses the VPN at that moment, not when the new descriptor
     * reaches its own client. Every established interface gets a generation. A handover makes its
     * command the owner only if no later interface and no revocation came in between; otherwise
     * that command's interface is already gone and it must be stopped as well.
     *
     * @param <T> what identifies a command, the start request in {@link VpnAPI}.
     */
    static final class VpnOwnership<T> {

        /** The result of {@link #established(long)}. */
        static final class Established<T> {
            final long generation;
            /** The command that held the interface just replaced, or null. */
            @Nullable final T displaced;

            private Established(long generation, @Nullable T displaced) {
                this.generation = generation;
                this.displaced = displaced;
            }
        }

        private long lastGeneration;
        /** Generation of the interface that is up, 0 when none is (never established, or revoked). */
        private long current;
        @Nullable private T owner;
        private long revocations;

        /** How many revocations so far: read before establish(), passed to {@link #established(long)}. */
        synchronized long revocations() {
            return revocations;
        }

        /**
         * A new interface was established, replacing any earlier one.
         *
         * @param revocationsBefore {@link #revocations()} from before establish().
         * @return null if a revocation came in since, which took the new interface down: it must
         * not be handed over.
         */
        @Nullable
        synchronized Established<T> established(long revocationsBefore) {
            if (revocations != revocationsBefore) return null;
            current = ++lastGeneration;
            T displaced = owner;
            owner = null;
            return new Established<>(current, displaced);
        }

        /**
         * The descriptor of interface {@code generation} reached {@code command}.
         *
         * @return true if {@code command} now owns the VPN; false if its interface was replaced or
         * revoked before the handover completed.
         */
        synchronized boolean handedOver(long generation, T command) {
            if (generation != current) return false;
            owner = command;
            return true;
        }

        /**
         * The system revoked the VPN.
         *
         * @return the command that held it, or null.
         */
        @Nullable
        synchronized T revoked() {
            revocations++;
            current = 0;
            T revoked = owner;
            owner = null;
            return revoked;
        }

    }



    /**
     * The service's start requests that are not finished yet. Android stops a started service
     * on {@code stopSelf(startId)} for the latest start id even while earlier requests still
     * have work, such as a consent wait on the service's executor, which onDestroy() shuts
     * down. So the service stops only when the last outstanding request finishes, with the
     * latest start id (a newer start, not yet counted, keeps it running).
     */
    static final class StartRequests {

        static final int KEEP_RUNNING = -1;

        private int outstanding;
        private int latestStartId;

        synchronized void started(int startId) {
            outstanding++;
            latestStartId = startId;
        }

        /** @return the start id to stop the service with, or {@link #KEEP_RUNNING}. */
        synchronized int finished() {
            if (outstanding > 0) outstanding--;
            return outstanding > 0 ? KEEP_RUNNING : latestStartId;
        }

    }



    /**
     * Lets the user approve a VPN request from a notification when Android does not allow the
     * consent dialog to open by itself, which is the case whenever no Termux window is visible
     * (a script, a boot task, Termux in the background). Tapping a notification may start an
     * activity from the background.
     */
    static final class VpnConsentNotification {

        private static final String CHANNEL_ID = "termux_api_vpn";
        private static final String CHANNEL_NAME = "VPN requests";

        private VpnConsentNotification() {}

        /** @return false if notifications of Termux:API are turned off, so none could be shown. */
        static boolean areEnabled(@NonNull Context context) {
            NotificationManager manager = getManager(context);
            if (!manager.areNotificationsEnabled()) return false;
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true;
            // The user can turn off just the VPN requests channel; it does not exist before
            // the first post() creates it, which is not turning it off.
            NotificationChannel channel = manager.getNotificationChannel(CHANNEL_ID);
            return channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
        }

        /**
         * Post the notification for one request.
         *
         * @param requestId tags the notification, so concurrent requests each get their own.
         * @param consentIntent starts the consent activity for this request.
         */
        static void post(@NonNull Context context, @NonNull String requestId, @NonNull Intent consentIntent,
                         long timeoutMillis) {
            NotificationManager manager = getManager(context);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(new NotificationChannel(CHANNEL_ID, CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH));
            }

            PendingIntent open = PendingIntent.getActivity(context, requestId.hashCode(), consentIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntentUtils.getPendingIntentImmutableFlag());
            Notification notification = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_vpn_key_black_24dp)
                .setContentTitle("Allow Termux VPN")
                .setContentText("A Termux command is asking to start a VPN. Tap to review.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setTimeoutAfter(timeoutMillis)
                .build();
            manager.notify(requestId, 0, notification);
        }

        static void cancel(@NonNull Context context, @NonNull String requestId) {
            getManager(context).cancel(requestId, 0);
        }

        private static NotificationManager getManager(Context context) {
            return (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        }

    }

}
