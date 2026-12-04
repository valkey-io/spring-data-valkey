/*
 * Copyright 2025-present the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.valkey.springframework.data.valkey.connection.valkeyglide;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import glide.api.models.configuration.ReadFrom;
import glide.api.models.exceptions.ClosingException;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import io.valkey.springframework.data.valkey.SettingsUtils;
import io.valkey.springframework.data.valkey.connection.ValkeyConnection;
import io.valkey.springframework.data.valkey.connection.ValkeyStandaloneConfiguration;
import io.valkey.springframework.data.valkey.connection.ValkeyStaticMasterReplicaConfiguration;
import io.valkey.springframework.data.valkey.core.Cursor;
import io.valkey.springframework.data.valkey.core.ScanOptions;
import io.valkey.springframework.data.valkey.test.condition.EnabledOnValkeyAvailable;

/**
 * Integration tests for {@link ValkeyGlideConnectionFactory} with a
 * {@link ValkeyStaticMasterReplicaConfiguration}. They use the primary at
 * {@link SettingsUtils#getPort()} and its two replicas on the next two ports, which
 * {@code make start} sets up, and are skipped when the replicas are not connected. The
 * authentication tests use the password-protected node on port 6382.
 *
 * @author Alexey Temnikov
 */
class ValkeyGlideStaticMasterReplicaIntegrationTests {

	private static final byte[] KEY = "glide:master-replica:key".getBytes(StandardCharsets.UTF_8);

	private static final byte[] VALUE = "value".getBytes(StandardCharsets.UTF_8);

	private static final String SCAN_PREFIX = "glide:master-replica:scan:";

	private static final byte[] CHANNEL = "glide:master-replica:channel".getBytes(StandardCharsets.UTF_8);

	private static final int PRIMARY = SettingsUtils.getPort();

	private static final int REPLICA_1 = PRIMARY + 1;

	private static final int REPLICA_2 = PRIMARY + 2;

	private static final int AUTHENTICATED_PORT = 6382;

	private ValkeyGlideConnectionFactory factory;

	@AfterEach
	void tearDown() {
		if (factory != null) {
			try (ValkeyConnection connection = factory.getConnection()) {
				connection.keyCommands().del(KEY);
			}
			factory.destroy();
		}
	}

	@Test
	void sendsWritesToThePrimaryWhereverItIsListed() {
		factory = createFactory(ReadFrom.PRIMARY, REPLICA_1, PRIMARY, REPLICA_2);

		assumeReplicasConnected();
		try (ValkeyConnection connection = factory.getConnection()) {
			connection.stringCommands().set(KEY, VALUE);

			assertThat(connection.stringCommands().get(KEY)).isEqualTo(VALUE);
			assertThat(role(connection)).isEqualTo("master");
		}
	}

	@Test
	void sendsReadsToReplicasWithPreferReplica() {
		factory = createFactory(ReadFrom.PREFER_REPLICA, PRIMARY, REPLICA_1, REPLICA_2);

		assumeReplicasConnected();
		try (ValkeyConnection connection = factory.getConnection()) {
			connection.stringCommands().set(KEY, VALUE);
			waitForReplicas(connection);

			for (int i = 0; i < 4; i++) {
				assertThat(role(connection)).isEqualTo("slave");
				assertThat(connection.stringCommands().get(KEY)).isEqualTo(VALUE);
			}
		}
	}

	@Test
	void selectsTheConfiguredDatabaseOnEveryNode() {
		ValkeyStaticMasterReplicaConfiguration configuration = masterReplica(PRIMARY, REPLICA_1, REPLICA_2);
		configuration.setDatabase(3);
		factory = new ValkeyGlideConnectionFactory(configuration, clientConfiguration(ReadFrom.PREFER_REPLICA));

		assumeReplicasConnected();
		try (ValkeyConnection connection = factory.getConnection()) {
			connection.stringCommands().set(KEY, VALUE);
			waitForReplicas(connection);

			assertThat(role(connection)).isEqualTo("slave");
			assertThat(connection.stringCommands().get(KEY)).isEqualTo(VALUE);
		}

		ValkeyGlideConnectionFactory databaseZero = createFactory(ReadFrom.PRIMARY, PRIMARY);
		try (ValkeyConnection connection = databaseZero.getConnection()) {
			assertThat(connection.stringCommands().get(KEY)).isNull();
		}
		finally {
			databaseZero.destroy();
		}
	}

	@Test
	void writesToTheConfiguredDatabase() {
		ValkeyStaticMasterReplicaConfiguration configuration = masterReplica(PRIMARY, REPLICA_1, REPLICA_2);
		configuration.setDatabase(1);
		factory = new ValkeyGlideConnectionFactory(configuration, clientConfiguration(ReadFrom.PRIMARY));

		assumeReplicasConnected();
		try (ValkeyConnection connection = factory.getConnection()) {
			connection.stringCommands().set(KEY, VALUE);
		}

		assertThat(getFromPrimary(1)).isEqualTo(VALUE);
		assertThat(getFromPrimary(0)).isNull();
	}

	@Test
	void runsTransactionsOnThePrimaryWithPreferReplica() {
		factory = createFactory(ReadFrom.PREFER_REPLICA, PRIMARY, REPLICA_1, REPLICA_2);

		assumeReplicasConnected();
		try (ValkeyConnection connection = factory.getConnection()) {
			connection.multi();
			connection.stringCommands().set(KEY, VALUE);
			connection.stringCommands().get(KEY);
			List<Object> results = connection.exec();

			assertThat(results).hasSize(2);
			assertThat(results.get(1)).isEqualTo(VALUE);
		}
	}

	@Test
	void scansAllKeysOnceWithPreferReplica() {
		factory = createFactory(ReadFrom.PREFER_REPLICA, PRIMARY, REPLICA_1, REPLICA_2);

		assumeReplicasConnected();
		try (ValkeyConnection connection = factory.getConnection()) {
			for (int i = 0; i < 500; i++) {
				connection.stringCommands().set(scanKey(i), VALUE);
			}
			waitForReplicas(connection);

			List<String> keys = new ArrayList<>();
			try (Cursor<byte[]> cursor = connection.keyCommands()
				.scan(ScanOptions.scanOptions().match(SCAN_PREFIX + "*").count(20).build())) {
				cursor.forEachRemaining((key) -> keys.add(new String(key, StandardCharsets.UTF_8)));
			}

			assertThat(keys).hasSize(500).doesNotHaveDuplicates();
		}
		finally {
			try (ValkeyConnection connection = factory.getConnection()) {
				for (int i = 0; i < 500; i++) {
					connection.keyCommands().del(scanKey(i));
				}
			}
		}
	}

	@ParameterizedTest
	@EnumSource(value = ReadFrom.class, names = { "PRIMARY", "PREFER_REPLICA" })
	void publishesToSubscribersWithPreferReplica(ReadFrom subscriberReadFrom) throws InterruptedException {
		factory = createFactory(ReadFrom.PREFER_REPLICA, PRIMARY, REPLICA_1, REPLICA_2);
		ValkeyGlideConnectionFactory subscriberFactory = createFactory(subscriberReadFrom, PRIMARY, REPLICA_1,
				REPLICA_2);
		BlockingQueue<String> messages = new LinkedBlockingQueue<>();

		assumeReplicasConnected();
		try (ValkeyConnection subscriber = subscriberFactory.getConnection();
				ValkeyConnection publisher = factory.getConnection()) {
			subscriber.subscribe(
					(message, pattern) -> messages.add(new String(message.getBody(), StandardCharsets.UTF_8)), CHANNEL);
			awaitSubscriberOn(
					subscriberReadFrom == ReadFrom.PRIMARY ? List.of(PRIMARY) : List.of(REPLICA_1, REPLICA_2));

			for (int i = 0; i < 4; i++) {
				publisher.publish(CHANNEL, ("message-" + i).getBytes(StandardCharsets.UTF_8));
			}

			for (int i = 0; i < 4; i++) {
				assertThat(messages.poll(5, TimeUnit.SECONDS)).isEqualTo("message-" + i);
			}
			subscriber.getSubscription().unsubscribe();
		}
		finally {
			subscriberFactory.destroy();
		}
	}

	@ParameterizedTest
	@EnumSource(value = ReadFrom.class, names = { "PRIMARY", "PREFER_REPLICA" })
	void failsToStartWhenThePrimaryIsUnreachable(ReadFrom readFrom) throws IOException {
		int unreachable = unusedPort();
		assumeReplicasConnected();
		ValkeyGlideConnectionFactory unreachablePrimary = new ValkeyGlideConnectionFactory(
				masterReplica(unreachable, REPLICA_1, REPLICA_2), shortConnectionTimeout(readFrom));

		try {
			assertThatIllegalStateException().isThrownBy(unreachablePrimary::afterPropertiesSet)
				.withMessage("Failed creating GlideClient")
				.havingRootCause()
				.isInstanceOf(ClosingException.class)
				.withMessageContaining("%s:%d".formatted(SettingsUtils.getHost(), unreachable));
			assertThatIllegalStateException().isThrownBy(unreachablePrimary::getConnection)
				.withMessage("Failed creating GlideClient");
		}
		finally {
			unreachablePrimary.destroy();
		}
	}

	@ParameterizedTest
	@EnumSource(value = ReadFrom.class, names = { "PRIMARY", "PREFER_REPLICA" })
	void failsToStartWithOnlyReplicas(ReadFrom readFrom) {
		assumeReplicasConnected();
		ValkeyGlideConnectionFactory replicasOnly = createFactory(readFrom, REPLICA_1, REPLICA_2);

		try {
			assertThatIllegalStateException().isThrownBy(replicasOnly::afterPropertiesSet)
				.withMessage("Failed creating GlideClient")
				.havingRootCause()
				.isInstanceOf(ClosingException.class)
				.withMessageContaining("No primary node found");
			assertThatIllegalStateException().isThrownBy(replicasOnly::getConnection)
				.withMessage("Failed creating GlideClient");
		}
		finally {
			replicasOnly.destroy();
		}
	}

	@Test
	void startsWhenAReplicaIsUnreachable() throws IOException {
		int unreachable = unusedPort();
		assumeReplicasConnected();
		factory = new ValkeyGlideConnectionFactory(masterReplica(PRIMARY, REPLICA_1, unreachable),
				shortConnectionTimeout(ReadFrom.PREFER_REPLICA));

		try (ValkeyConnection connection = factory.getConnection()) {
			connection.stringCommands().set(KEY, VALUE);
			waitForReplicas(connection);

			assertThat(role(connection)).isEqualTo("slave");
			assertThat(connection.stringCommands().get(KEY)).isEqualTo(VALUE);
		}
	}

	@Test
	@EnabledOnValkeyAvailable(AUTHENTICATED_PORT)
	void connectsWithPasswordAuthentication() {
		ValkeyStaticMasterReplicaConfiguration configuration = masterReplica(AUTHENTICATED_PORT);
		configuration.setPassword("foobared");

		assertConnectsAs(configuration, "default");
	}

	@Test
	@EnabledOnValkeyAvailable(AUTHENTICATED_PORT)
	void connectsWithAclAuthentication() {
		ValkeyStaticMasterReplicaConfiguration configuration = masterReplica(AUTHENTICATED_PORT);
		configuration.setUsername("spring");
		configuration.setPassword("data");

		assertConnectsAs(configuration, "spring");
	}

	@Test
	void rejectsAConfigurationWithoutNodes() {
		ValkeyGlideConnectionFactory empty = new ValkeyGlideConnectionFactory(
				new ValkeyStaticMasterReplicaConfiguration(), clientConfiguration(ReadFrom.PRIMARY));

		assertThatIllegalStateException().isThrownBy(empty::afterPropertiesSet)
			.withMessage("ValkeyStaticMasterReplicaConfiguration must contain at least one node");
	}

	private static ValkeyGlideConnectionFactory createFactory(ReadFrom readFrom, int... ports) {
		return new ValkeyGlideConnectionFactory(masterReplica(ports), clientConfiguration(readFrom));
	}

	private static ValkeyStaticMasterReplicaConfiguration masterReplica(int... ports) {
		ValkeyStaticMasterReplicaConfiguration configuration = new ValkeyStaticMasterReplicaConfiguration();
		for (int port : ports) {
			configuration.addNode(SettingsUtils.getHost(), port);
		}
		return configuration;
	}

	private static ValkeyGlideClientConfiguration clientConfiguration(ReadFrom readFrom) {
		return ValkeyGlideClientConfiguration.builder().readFrom(readFrom).maxPoolSize(1).build();
	}

	private static ValkeyGlideClientConfiguration shortConnectionTimeout(ReadFrom readFrom) {
		return ValkeyGlideClientConfiguration.builder()
			.readFrom(readFrom)
			.connectionTimeout(Duration.ofMillis(500))
			.maxPoolSize(1)
			.build();
	}

	private static int unusedPort() throws IOException {
		try (ServerSocket socket = new ServerSocket(0)) {
			return socket.getLocalPort();
		}
	}

	private static void assertConnectsAs(ValkeyStaticMasterReplicaConfiguration configuration, String user) {
		ValkeyGlideConnectionFactory authenticated = new ValkeyGlideConnectionFactory(configuration,
				clientConfiguration(ReadFrom.PRIMARY));
		try (ValkeyConnection connection = authenticated.getConnection()) {
			assertThat(connection.ping()).isEqualTo("PONG");
			assertThat((byte[]) connection.execute("ACL", "WHOAMI".getBytes(StandardCharsets.UTF_8)))
				.asString(StandardCharsets.UTF_8)
				.isEqualTo(user);
		}
		finally {
			authenticated.destroy();
		}
	}

	private static void assumeReplicasConnected() {
		ValkeyGlideConnectionFactory primary = createFactory(ReadFrom.PRIMARY, PRIMARY);
		try (ValkeyConnection connection = primary.getConnection()) {
			String replicas = connection.serverCommands().info("replication").getProperty("connected_slaves", "0");
			assumeTrue(Integer.parseInt(replicas) >= 2,
					"Two replicas must be connected to %s:%d".formatted(SettingsUtils.getHost(), PRIMARY));
		}
		finally {
			primary.destroy();
		}
	}

	private static byte[] getFromPrimary(int database) {
		ValkeyStandaloneConfiguration standalone = new ValkeyStandaloneConfiguration(SettingsUtils.getHost(), PRIMARY);
		standalone.setDatabase(database);
		ValkeyGlideConnectionFactory standaloneFactory = new ValkeyGlideConnectionFactory(standalone,
				ValkeyGlideClientConfiguration.builder().maxPoolSize(1).build());
		try (ValkeyConnection connection = standaloneFactory.getConnection()) {
			return connection.stringCommands().get(KEY);
		}
		finally {
			standaloneFactory.destroy();
		}
	}

	/**
	 * Waits until the subscriber's connection is subscribed to {@link #CHANNEL} on one of
	 * the given nodes, and checks that no other node has a subscriber. A GLIDE client
	 * does not connect to a single replica, so the nodes are asked through Lettuce.
	 */
	private static void awaitSubscriberOn(List<Integer> ports) throws InterruptedException {
		RedisClient client = RedisClient.create();
		List<StatefulRedisConnection<byte[], byte[]>> expected = new ArrayList<>();
		List<StatefulRedisConnection<byte[], byte[]>> others = new ArrayList<>();
		try {
			for (int port : List.of(PRIMARY, REPLICA_1, REPLICA_2)) {
				(ports.contains(port) ? expected : others)
					.add(client.connect(ByteArrayCodec.INSTANCE, RedisURI.create(SettingsUtils.getHost(), port)));
			}

			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			while (subscribers(expected) < 1 && System.nanoTime() < deadline) {
				Thread.sleep(50);
			}
			assertThat(subscribers(expected)).isEqualTo(1);
			assertThat(subscribers(others)).isZero();
		}
		finally {
			expected.forEach(StatefulRedisConnection::close);
			others.forEach(StatefulRedisConnection::close);
			client.shutdown();
		}
	}

	private static long subscribers(List<StatefulRedisConnection<byte[], byte[]>> connections) {
		return connections.stream()
			.flatMap((connection) -> connection.sync().pubsubNumsub(CHANNEL).values().stream())
			.mapToLong(Long::longValue)
			.sum();
	}

	private static byte[] scanKey(int i) {
		return (SCAN_PREFIX + i).getBytes(StandardCharsets.UTF_8);
	}

	private static String role(ValkeyConnection connection) {
		return connection.serverCommands().info("replication").getProperty("role");
	}

	private static void waitForReplicas(ValkeyConnection connection) {
		Object acknowledged = connection.execute("WAIT", "2".getBytes(StandardCharsets.UTF_8),
				"5000".getBytes(StandardCharsets.UTF_8));
		assertThat(acknowledged).isEqualTo(2L);
	}

}
