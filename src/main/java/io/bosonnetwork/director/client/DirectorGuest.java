/*
 * Copyright (c) 2023 -      bosonnetwork.io
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package io.bosonnetwork.director.client;

import static io.bosonnetwork.director.client.DirectorTransport.encode;
import static io.bosonnetwork.director.client.DirectorTransport.requiredString;

import java.net.URL;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import org.jspecify.annotations.NullUnmarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.bosonnetwork.Id;
import io.bosonnetwork.crypto.CryptoBox;
import io.bosonnetwork.crypto.CryptoException;
import io.bosonnetwork.crypto.Random;
import io.bosonnetwork.crypto.Signature;
import io.bosonnetwork.director.client.exceptions.DirectorException;
import io.bosonnetwork.director.client.exceptions.NotFoundException;
import io.bosonnetwork.director.client.exceptions.RegistrationDeniedException;
import io.bosonnetwork.director.client.exceptions.RegistrationExpiredException;
import io.bosonnetwork.json.Json;

/**
 * An asynchronous client for what a Boson Director offers to anyone, without signing in: the node's
 * identity, status and plans, how the node signs users up, where an OAuth sign-in starts, and a new
 * device asking to join an existing account.
 * <p>
 * Acting as a user takes a {@link DirectorClient}; an OAuth sign-in in progress, a {@link DirectorOAuth}.
 *
 * <h2>Joining an account from a new device</h2>
 * The new device, which holds only its own key, asks to join with
 * {@link #requestDeviceRegistration(Signature.KeyPair, String, String)} and shows the
 * {@linkplain DeviceRegistration#getPairingCode() pairing code} of the request to a device already
 * registered to the user, typically as a QR code. That device approves with
 * {@link DirectorClient#approveDeviceRegistration(PairingCode)}, sealing the user key to the code, and the
 * new device - waiting in {@link #finishDeviceRegistration(DeviceRegistration)} - receives the user key.
 * The Director relays the key without being able to read it.
 *
 * <h2>Transport security, errors and threading</h2>
 * As for {@link DirectorClient}: the node id, when configured, pins a self-signed certificate; a refused
 * call fails with a {@link DirectorException} carrying the HTTP status; invalid arguments throw at once; a
 * call made on a Vert.x context completes on it. Call {@link #close()} when done.
 */
public class DirectorGuest {
	// Size of the random nonce a device signs to prove it holds its key.
	private static final int NONCE_SIZE = 32;

	// The scope of the sessions an OAuth sign-in started here gets: the client API.
	private static final String OAUTH_SCOPE = "client";

	// How long finishDeviceRegistration waits for the user to answer. The Director holds the request
	// until the registration is approved, denied or expired - three minutes after it was made - so this
	// only has to outlast that.
	private static final long REGISTRATION_WAIT = TimeUnit.MINUTES.toMillis(4);

	// How long a long poll may go without a byte before it fails: the Director holds one for 50 seconds at
	// most, then answers, and the client polls again.
	private static final long LONG_POLL_IDLE_TIMEOUT = TimeUnit.SECONDS.toMillis(65);

	private final URL directorUrl;
	private final DirectorTransport transport;

	private static final Logger log = LoggerFactory.getLogger(DirectorGuest.class);

	private DirectorGuest(Builder builder) {
		Vertx vertx = Objects.requireNonNull(builder.vertx, "Vert.x instance must be set");
		this.directorUrl = Objects.requireNonNull(builder.directorUrl, "directorUrl must be set");
		// Spans two APIs, the sign-in (/auth) and the client one (/client): paths name their API.
		this.transport = new DirectorTransport(vertx, directorUrl, "", builder.nodeId, builder.resolveToAddress, builder.callbackExecutor, log);
	}

	/**
	 * Creates a new {@link Builder}.
	 *
	 * @return a new builder
	 */
	public static Builder builder() {
		return new Builder();
	}

	/**
	 * Returns the URL of the Director this client talks to.
	 *
	 * @return the Director URL
	 */
	public URL getDirectorUrl() {
		return directorUrl;
	}

	/**
	 * Closes the client and releases its connections. Calls made after closing throw
	 * {@link IllegalStateException}.
	 *
	 * @return a future completing when the client is closed
	 */
	public CompletableFuture<Void> close() {
		return transport.deliver(transport.close());
	}

	/**
	 * Tells whether {@link #close()} has been called.
	 *
	 * @return {@code true} if the client is closed
	 */
	public boolean isClosed() {
		return transport.isClosed();
	}

	// ---- Node ----------------------------------------------------------------------------------

	/**
	 * Gets the Boson id of the super node the Director runs on.
	 *
	 * @return a future completing with the node id
	 */
	public CompletableFuture<Id> getNodeId() {
		transport.checkOpen();
		return transport.deliver(transport.call(HttpMethod.GET, "/client/id", null, null)
				.compose(res -> res.idField("id")));
	}

	/**
	 * Gets the status of the super node: what it is, what it runs and which services it offers.
	 *
	 * @return a future completing with the node status
	 */
	public CompletableFuture<NodeStatus> getNodeStatus() {
		transport.checkOpen();
		return transport.deliver(transport.call(HttpMethod.GET, "/client/node", null, null)
				.compose(res -> res.json(NodeStatus.class)));
	}

	/**
	 * Lists the plans the node offers.
	 *
	 * @return a future completing with the active plans
	 */
	public CompletableFuture<List<Plan>> getPlans() {
		transport.checkOpen();
		return transport.deliver(transport.call(HttpMethod.GET, "/client/plans", null, null)
				.compose(res -> res.jsonList(Plan.class)));
	}

	// ---- Sign-up and OAuth ---------------------------------------------------------------------

	/**
	 * Gets how the node signs users up: whether it accepts proof-of-work registration, and whether users
	 * can sign up through OAuth. Answering it has no side effect on the node.
	 *
	 * @return a future completing with the registration options; it fails with {@link NotFoundException}
	 *         on a Director too old to report them
	 */
	public CompletableFuture<RegistrationOptions> getRegistrationOptions() {
		transport.checkOpen();
		return transport.deliver(transport.call(HttpMethod.GET, "/client/registration", null, null)
				.compose(res -> res.json(RegistrationOptions.class)));
	}

	/**
	 * Lists the OAuth providers the node signs users in with. Empty when the node has none configured.
	 *
	 * @return a future completing with the providers
	 */
	public CompletableFuture<List<AuthProvider>> getProviders() {
		transport.checkOpen();
		return transport.deliver(transport.call(HttpMethod.GET, "/auth/providers", null, null)
				.compose(res -> res.jsonList(AuthProvider.class)));
	}

	/**
	 * Returns the URL that starts an OAuth sign-in with a provider, to open in a browser. After the
	 * provider signs the user in, the Director redirects the browser to {@code redirectUri}, adding the
	 * session token as a {@code token} parameter, or an {@code error} parameter if the sign-in failed:
	 * in the query for an app's own scheme, in the fragment for a web page. The Director returns only to
	 * its own site and to the addresses its {@code oauth.allowedRedirects} configuration allows (by
	 * default the Boson Identity App Link, {@code https://bosonnetwork.io/identity/auth}); any other app
	 * signs in as a community app, with a client ID metadata document and PKCE (see the Director's
	 * client API docs). Continue the sign-in
	 * with a {@link DirectorOAuth} built with that token. Makes no request.
	 *
	 * @param provider the provider id, as {@link #getProviders()} lists it
	 * @param redirectUri where the Director sends the browser back to, such as an app's own URI scheme
	 * @return the URL to open
	 * @throws IllegalArgumentException if the provider or the redirect URI is empty
	 */
	public String authorizeUrl(String provider, String redirectUri) {
		Objects.requireNonNull(provider, "provider");
		Objects.requireNonNull(redirectUri, "redirectUri");
		if (provider.isEmpty())
			throw new IllegalArgumentException("provider is empty");
		if (redirectUri.isEmpty())
			throw new IllegalArgumentException("redirectUri is empty");

		return directorUrl.getProtocol() + "://" + directorUrl.getAuthority() +
				directorUrl.getPath().replaceAll("/+$", "") + DirectorTransport.API_VERSION_PREFIX +
				"/auth/oauth/" + encode(provider) + "/authorize" +
				"?redirect_uri=" + encode(redirectUri) + "&scope=" + OAUTH_SCOPE;
	}

	// ---- Resetting a forgotten passphrase -------------------------------------------------------

	/**
	 * Returns the URL that resets a forgotten passphrase through a linked OAuth account, to open in a
	 * browser. The provider vouches for an account linked to the user, and the Director sends the browser
	 * to {@code redirectUri} with a reset grant ({@code #grant=...}), or {@code #error=reset_failed}, in the
	 * fragment. Set the new passphrase with {@link #resetPassphrase(String, String)}. The Director returns
	 * a grant only to its own site or an allowed {@code https} address (an App Link, such as Boson
	 * Identity's), never to an app's own scheme. Makes no request.
	 *
	 * @param provider the provider id, as {@link #getProviders()} lists it
	 * @param redirectUri where the Director sends the browser back to
	 * @return the URL to open
	 * @throws IllegalArgumentException if the provider or the redirect URI is empty
	 */
	public String passphraseResetUrl(String provider, String redirectUri) {
		return authorizeUrl(provider, redirectUri) + "&purpose=passphrase-reset";
	}

	/**
	 * Uses up one of the user's recovery codes, and gets a reset grant for it: the way back in when the
	 * passphrase is forgotten. Needs no session. The grant is good once, for a few minutes; set the new
	 * passphrase with {@link #resetPassphrase(String, String)}.
	 *
	 * @param userId the user
	 * @param code   the recovery code as the user typed it; case, dashes and spaces do not matter
	 * @return a future completing with the reset grant; it fails with
	 *         {@link io.bosonnetwork.director.client.exceptions.ForbiddenException} if the code is not one of
	 *         the user's unused codes, or the user has no passphrase
	 */
	public CompletableFuture<String> redeemRecoveryCode(Id userId, String code) {
		transport.checkOpen();
		Objects.requireNonNull(userId, "userId");
		Objects.requireNonNull(code, "code");

		Map<String, @Nullable Object> body = new LinkedHashMap<>();
		body.put("userId", userId);
		body.put("code", code);
		return transport.deliver(transport.call(HttpMethod.POST, "/client/passphrase/reset/code", body, null)
				.compose(res -> res.stringField("grant")));
	}

	/**
	 * Sets a new passphrase with a reset grant, which is used up. The Director records the reset.
	 *
	 * @param grant      the reset grant, from {@link #redeemRecoveryCode(Id, String)} or another recovery
	 *                   method
	 * @param passphrase the new passphrase: at least 8 characters, at least 5 different
	 * @return a future completing when the passphrase is reset; it fails with
	 *         {@link io.bosonnetwork.director.client.exceptions.UnauthorizedException} if the grant is used,
	 *         expired or unknown, or
	 *         {@link io.bosonnetwork.director.client.exceptions.InvalidRequestException} if the passphrase
	 *         is too weak (the grant stays good)
	 */
	public CompletableFuture<Void> resetPassphrase(String grant, String passphrase) {
		transport.checkOpen();
		Objects.requireNonNull(grant, "grant");
		Objects.requireNonNull(passphrase, "passphrase");

		Map<String, @Nullable Object> body = new LinkedHashMap<>();
		body.put("grant", grant);
		body.put("passphrase", passphrase);
		return transport.deliver(transport.call(HttpMethod.POST, "/client/passphrase/reset", body, null)
				.<Void>mapEmpty());
	}

	// ---- Joining an account from a new device --------------------------------------------------

	/**
	 * Asks to register a new device to an existing account. The request names no user: the user who
	 * approves it decides which account the device joins. Show the returned registration's
	 * {@linkplain DeviceRegistration#getPairingCode() pairing code} to a device registered to the user,
	 * then wait for the answer with {@link #finishDeviceRegistration(DeviceRegistration)}. The request
	 * expires after three minutes.
	 *
	 * @param deviceKey the key pair of the new device; it signs the request and is not sent
	 * @param deviceName a name for the device, shown to the user
	 * @param appName the name of the app the device runs
	 * @return a future completing with the pending registration; it fails with
	 *         {@link io.bosonnetwork.director.client.exceptions.ConflictException} if the device is already
	 *         registered
	 */
	public CompletableFuture<DeviceRegistration> requestDeviceRegistration(Signature.KeyPair deviceKey,
			String deviceName, String appName) {
		return requestDeviceRegistration(deviceKey, deviceName, appName, false);
	}

	/**
	 * Asks to join a user's account with a new device, as
	 * {@link #requestDeviceRegistration(Signature.KeyPair, String, String)} does, saying whether the device
	 * needs the user key. An app that acts as the user itself (Photon, for one) asks for it; approving the
	 * request then hands the key over, sealed to the pairing code. A device that does not ask never gets it.
	 *
	 * @param deviceKey the key pair of the new device; it signs the request and is not sent
	 * @param deviceName a name for the device, shown to the user
	 * @param appName the name of the app the device runs
	 * @param wantsUserKey whether the device needs the user key
	 * @return a future completing with the pending registration; it fails with
	 *         {@link io.bosonnetwork.director.client.exceptions.ConflictException} if the device is already
	 *         registered
	 */
	public CompletableFuture<DeviceRegistration> requestDeviceRegistration(Signature.KeyPair deviceKey,
			String deviceName, String appName, boolean wantsUserKey) {
		transport.checkOpen();
		Objects.requireNonNull(deviceKey, "deviceKey");
		Objects.requireNonNull(deviceName, "deviceName");
		Objects.requireNonNull(appName, "appName");

		Map<String, @Nullable Object> body = signedByDevice(deviceKey);
		body.put("deviceName", deviceName);
		body.put("appName", appName);
		if (wantsUserKey)
			body.put("wantsUserKey", true);
		return transport.deliver(transport.call(HttpMethod.POST, "/client/devices/registrations", body, null)
				.compose(res -> res.stringField("registrationId"))
				.map(id -> new DeviceRegistration(id, deviceKey, CryptoBox.KeyPair.random(), wantsUserKey)));
	}

	/**
	 * Waits for the user to answer a registration request. The Director holds this call until the request
	 * is approved, denied or expired, so it may take minutes to complete. On approval the device is
	 * registered to the user, and, if it asked for it, receives the user key the approving device sealed
	 * to the request.
	 *
	 * @param registration the pending registration
	 * @return a future completing with the approval; it fails with {@link RegistrationDeniedException} if the
	 *         user denied the request, {@link RegistrationExpiredException} if it expired, or
	 *         {@link NotFoundException} if the Director has no such request
	 */
	public CompletableFuture<DeviceApproval> finishDeviceRegistration(DeviceRegistration registration) {
		transport.checkOpen();
		Objects.requireNonNull(registration, "registration");

		Map<String, @Nullable Object> body = signedByDevice(registration.deviceKey());
		Future<DeviceApproval> approval = transport.call(HttpMethod.POST,
						"/client" + DirectorClient.registrationPath(registration.getRegistrationId()), body, null,
						REGISTRATION_WAIT)
				.recover(e -> Future.failedFuture(registrationFailure(e)))
				.compose(res -> res.decode(content -> openApproval(registration, new JsonObject(content))));
		return transport.deliver(approval);
	}

	/**
	 * Asks to be signed in by the user's Boson Identity app, as a web page does: show the returned
	 * {@linkplain PendingSignIn#getCode() code} as a QR code with its {@linkplain PendingSignIn#getNumber()
	 * number}, then collect the session with {@link #finishSignIn(PendingSignIn)}. The request expires after
	 * two minutes.
	 *
	 * @param app what to sign in to: {@link SignInRequest#APP_PORTAL} or {@link SignInRequest#APP_ADMIN}
	 * @return a future completing with the pending sign-in
	 */
	public CompletableFuture<PendingSignIn> requestSignIn(String app) {
		transport.checkOpen();
		Objects.requireNonNull(app, "app");
		byte[] secret = Random.randomBytes(32);
		byte[] hash;
		try {
			hash = java.security.MessageDigest.getInstance("SHA-256").digest(secret);
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
		Map<String, @Nullable Object> body = new LinkedHashMap<>();
		body.put("app", app);
		body.put("secretHash", hash);
		return transport.deliver(transport.call(HttpMethod.POST, "/client/auth/requests", body, null)
				.compose(res -> res.decode(content -> {
					JsonObject json = new JsonObject(content);
					return new PendingSignIn(requiredString(json, "requestId"), json.getInteger("number"), secret);
				})));
	}

	/**
	 * Waits for the user to answer a sign-in request in the app. The Director holds this call until the
	 * request is answered or expires.
	 *
	 * @param signIn the pending sign-in
	 * @return a future completing with the session token; it fails with {@link RegistrationDeniedException}
	 *         if the user refused, or {@link RegistrationExpiredException} if it expired
	 */
	public CompletableFuture<String> finishSignIn(PendingSignIn signIn) {
		transport.checkOpen();
		Objects.requireNonNull(signIn, "signIn");
		Map<String, @Nullable Object> body = new LinkedHashMap<>();
		body.put("secret", signIn.secret());
		return transport.deliver(transport.call(HttpMethod.POST,
						"/client" + DirectorClient.signInPath(signIn.getRequestId()), body, null, REGISTRATION_WAIT)
				.recover(e -> Future.failedFuture(registrationFailure(e)))
				.compose(res -> res.stringField("token")));
	}

	// ---- Enrolling as an administrator ---------------------------------------------------------

	/**
	 * Claims an administrator's enrollment request, scanned from the node's console, for the user of
	 * {@code userKey}. Build this client for the code's Director and node: its {@linkplain
	 * EnrollmentCode#getUrl() URL} and {@linkplain EnrollmentCode#getNodeId() node id}. The user key and the
	 * device key each sign the claim, bound to the node and the request; neither key is sent. The first
	 * claim holds the request: show the returned {@linkplain PendingEnrollment#getNumber() number}, which the
	 * owner types on the console, and wait for the answer with {@link #finishEnrollment(PendingEnrollment)}.
	 * <p>
	 * On approval the user is an administrator of the node, with the device registered to it (as an app,
	 * {@code app}); a user without an account on the node gets one. The device itself is not made an
	 * administrator's: admin work stays with the user key.
	 *
	 * @param code       the enrollment code
	 * @param userKey    the user's key pair
	 * @param deviceKey  this device's key pair
	 * @param deviceName a name for the device, shown on the console and to the user
	 * @param app        the name of the app the device runs
	 * @return a future completing with the pending enrollment; it fails with
	 *         {@link io.bosonnetwork.director.client.exceptions.ConflictException} if another app claimed the
	 *         request first, or the device is registered to another user,
	 *         {@link io.bosonnetwork.director.client.exceptions.ForbiddenException} if the user's account on
	 *         the node is deactivated, {@link NotFoundException} if there is no such request, or a
	 *         {@link DirectorException} of status 410 if it ended
	 * @throws IllegalArgumentException if the user key and the device key are the same
	 */
	public CompletableFuture<PendingEnrollment> claimEnrollment(EnrollmentCode code, Signature.KeyPair userKey,
			Signature.KeyPair deviceKey, String deviceName, String app) {
		transport.checkOpen();
		Objects.requireNonNull(code, "code");
		Objects.requireNonNull(userKey, "userKey");
		Objects.requireNonNull(deviceKey, "deviceKey");
		Objects.requireNonNull(deviceName, "deviceName");
		Objects.requireNonNull(app, "app");
		Id userId = Id.of(userKey.publicKey().bytes());
		Id deviceId = Id.of(deviceKey.publicKey().bytes());
		if (userId.equals(deviceId))
			throw new IllegalArgumentException("The device key must not be the user key");

		byte[] nonce = Random.randomBytes(NONCE_SIZE);
		Map<String, @Nullable Object> body = new LinkedHashMap<>();
		body.put("userId", userId);
		body.put("deviceId", deviceId);
		body.put("deviceName", deviceName);
		body.put("app", app);
		body.put("nonce", nonce);
		body.put("userSig", userKey.privateKey().sign(code.claimMessage(userId, nonce)));
		body.put("deviceSig", deviceKey.privateKey().sign(code.claimMessage(deviceId, nonce)));
		return transport.deliver(transport.call(HttpMethod.POST, enrollmentPath(code.getRequestId()), body, null)
				.compose(res -> res.decode(content -> {
					JsonObject json = new JsonObject(content);
					Integer number = json.getInteger("number");
					if (number == null)
						throw new IllegalArgumentException("missing 'number'");
					long expiresAt = System.currentTimeMillis() + json.getLong("expiresIn", 0L) * 1000;
					return new PendingEnrollment(code, deviceId, number, expiresAt);
				})));
	}

	/**
	 * Waits for the console to answer a claimed enrollment request. The Director holds each call for a
	 * while, and the client asks again until the request is answered, so this may take minutes.
	 *
	 * @param enrollment the pending enrollment
	 * @return a future completing when the request is approved: the user is an administrator of the node;
	 *         it fails with {@link RegistrationDeniedException} if the request was denied (on the console, or
	 *         after wrong numbers), {@link RegistrationExpiredException} if it expired, or
	 *         {@link NotFoundException} if the Director has no such request for this device
	 */
	public CompletableFuture<Void> finishEnrollment(PendingEnrollment enrollment) {
		transport.checkOpen();
		Objects.requireNonNull(enrollment, "enrollment");
		String path = enrollmentPath(enrollment.getCode().getRequestId()) + "?deviceId=" +
				enrollment.getDeviceId().toBase58String();
		return transport.deliver(pollEnrollment(path));
	}

	private Future<Void> pollEnrollment(String path) {
		return transport.call(HttpMethod.GET, path, null, null, LONG_POLL_IDLE_TIMEOUT)
				.compose(res -> res.stringField("state"))
				.compose(state -> switch (state) {
					case "approved" -> Future.<Void>succeededFuture();
					case "denied" -> Future.<Void>failedFuture(new RegistrationDeniedException("The enrollment was denied"));
					case "expired" -> Future.<Void>failedFuture(new RegistrationExpiredException("The enrollment request expired"));
					default -> transport.isClosed() ? Future.<Void>failedFuture(new IllegalStateException("Client is closed")) :
							pollEnrollment(path);
				});
	}

	private static String enrollmentPath(Id requestId) {
		return "/client/enrollments/" + requestId.toBase58String();
	}

	// The statuses the Director finishes a registration with mean other things elsewhere: typed here only.
	private static Throwable registrationFailure(Throwable e) {
		if (e instanceof DirectorException de && !(de instanceof NotFoundException)) {
			if (de.getStatus() == RegistrationDeniedException.STATUS)
				return new RegistrationDeniedException(de.getMessage());
			if (de.getStatus() == RegistrationExpiredException.STATUS)
				return new RegistrationExpiredException(de.getMessage());
		}
		return e;
	}

	// Opens the user key sealed to the registration, if one came, and checks it is the key of the user the
	// Director names: a key that is not would make the device act as someone else.
	private static DeviceApproval openApproval(DeviceRegistration registration, JsonObject json)
			throws CryptoException {
		Id userId = Id.of(requiredString(json, "userId"));
		String sealedText = json.getString("userPrivateKey");
		if (sealedText == null) {
			// A device that needs the user key can't work without it: approved without it is a failure.
			if (registration.wantsUserKey())
				throw new IllegalStateException("the registration was approved without the user key it asked for");
			return new DeviceApproval(userId, null);
		}
		byte[] sealed = Json.BASE64_DECODER.decode(sealedText);
		CryptoBox.KeyPair sealingKey = registration.sealingKey();
		byte[] privateKey = CryptoBox.decryptSealed(sealed, sealingKey.publicKey(), sealingKey.privateKey());
		Signature.KeyPair userKey = Signature.KeyPair.fromPrivateKey(privateKey);
		if (!Id.of(userKey.publicKey().bytes()).equals(userId))
			throw new IllegalArgumentException("the relayed key is not the key of user " + userId);

		return new DeviceApproval(userId, userKey);
	}

	// The device id with a fresh nonce signed by the device: how a device without an account proves it
	// holds its key.
	private static Map<String, @Nullable Object> signedByDevice(Signature.KeyPair deviceKey) {
		byte[] nonce = Random.randomBytes(NONCE_SIZE);
		Map<String, @Nullable Object> body = new LinkedHashMap<>();
		body.put("deviceId", Id.of(deviceKey.publicKey().bytes()));
		body.put("nonce", nonce);
		body.put("sig", deviceKey.privateKey().sign(nonce));
		return body;
	}

	/**
	 * Fluent builder for {@link DirectorGuest}. The Director URL is required. Not thread-safe.
	 */
	@NullUnmarked
	public static class Builder extends DirectorBuilder<Builder> {
		private Builder() {
		}

		/**
		 * Validates the configuration and builds the client.
		 *
		 * @return the client, ready to use
		 * @throws IllegalStateException if Vert.x or the Director URL is missing
		 */
		public DirectorGuest build() {
			try {
				return new DirectorGuest(this);
			} catch (NullPointerException | IllegalArgumentException e) {
				throw new IllegalStateException("Invalid DirectorGuest configuration: " + e.getMessage(), e);
			}
		}
	}
}
