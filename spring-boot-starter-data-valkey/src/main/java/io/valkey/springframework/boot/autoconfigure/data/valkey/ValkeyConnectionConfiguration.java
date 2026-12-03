/*
 * Copyright 2012-present the original author or authors.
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

package io.valkey.springframework.boot.autoconfigure.data.valkey;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import org.springframework.beans.factory.ObjectProvider;
import io.valkey.springframework.boot.autoconfigure.data.valkey.ValkeyConnectionDetails.Cluster;
import io.valkey.springframework.boot.autoconfigure.data.valkey.ValkeyConnectionDetails.Node;
import io.valkey.springframework.boot.autoconfigure.data.valkey.ValkeyConnectionDetails.Sentinel;
import io.valkey.springframework.boot.autoconfigure.data.valkey.ValkeyConnectionDetails.Standalone;
import io.valkey.springframework.boot.autoconfigure.data.valkey.ValkeyProperties.Pool;
import org.springframework.boot.ssl.SslBundle;
import io.valkey.springframework.data.valkey.connection.ValkeyClusterConfiguration;
import io.valkey.springframework.data.valkey.connection.ValkeyNode;
import io.valkey.springframework.data.valkey.connection.ValkeyPassword;
import io.valkey.springframework.data.valkey.connection.ValkeySentinelConfiguration;
import io.valkey.springframework.data.valkey.connection.ValkeyStandaloneConfiguration;
import io.valkey.springframework.data.valkey.connection.ValkeyStaticMasterReplicaConfiguration;
import org.springframework.util.Assert;
import org.springframework.util.ClassUtils;

/**
 * Base Valkey connection configuration.
 *
 * @author Mark Paluch
 * @author Stephane Nicoll
 * @author Alen Turkovic
 * @author Scott Frederick
 * @author Eddú Meléndez
 * @author Moritz Halbritter
 * @author Andy Wilkinson
 * @author Phillip Webb
 * @author Yanming Zhou
 * @author Alexey Temnikov
 */
abstract class ValkeyConnectionConfiguration {

	private static final boolean COMMONS_POOL2_AVAILABLE = ClassUtils.isPresent("org.apache.commons.pool2.ObjectPool",
			ValkeyConnectionConfiguration.class.getClassLoader());

	private final ValkeyProperties properties;

	private final @Nullable ValkeyStandaloneConfiguration standaloneConfiguration;

	private final @Nullable ValkeySentinelConfiguration sentinelConfiguration;

	private final @Nullable ValkeyClusterConfiguration clusterConfiguration;

	private final @Nullable ValkeyStaticMasterReplicaConfiguration masterReplicaConfiguration;

	private final ValkeyConnectionDetails connectionDetails;

	protected final Mode mode;

	protected ValkeyConnectionConfiguration(ValkeyProperties properties,
			ValkeyConnectionDetails connectionDetails,
			ObjectProvider<ValkeyStandaloneConfiguration> standaloneConfigurationProvider,
			ObjectProvider<ValkeySentinelConfiguration> sentinelConfigurationProvider,
			ObjectProvider<ValkeyClusterConfiguration> clusterConfigurationProvider,
			ObjectProvider<ValkeyStaticMasterReplicaConfiguration> masterReplicaConfiguration) {
		this.properties = properties;
		this.standaloneConfiguration = standaloneConfigurationProvider.getIfAvailable();
		this.sentinelConfiguration = sentinelConfigurationProvider.getIfAvailable();
		this.clusterConfiguration = clusterConfigurationProvider.getIfAvailable();
		this.masterReplicaConfiguration = masterReplicaConfiguration.getIfAvailable();
		this.connectionDetails = connectionDetails;
		this.mode = determineMode();
	}

	protected final ValkeyStandaloneConfiguration getStandaloneConfig() {
		if (this.standaloneConfiguration != null) {
			return this.standaloneConfiguration;
		}
		ValkeyStandaloneConfiguration config = new ValkeyStandaloneConfiguration();
		Standalone standalone = this.connectionDetails.getStandalone();
		Assert.state(standalone != null, "'standalone' must not be null");
		config.setHostName(standalone.getHost());
		config.setPort(standalone.getPort());
		config.setUsername(this.connectionDetails.getUsername());
		config.setPassword(ValkeyPassword.of(this.connectionDetails.getPassword()));
		config.setDatabase(standalone.getDatabase());
		return config;
	}

	protected final @Nullable ValkeySentinelConfiguration getSentinelConfig() {
		if (this.sentinelConfiguration != null) {
			return this.sentinelConfiguration;
		}
		if (this.connectionDetails.getSentinel() != null) {
			ValkeySentinelConfiguration config = new ValkeySentinelConfiguration();
			config.master(this.connectionDetails.getSentinel().getMaster());
			config.setSentinels(createSentinels(this.connectionDetails.getSentinel()));
			config.setUsername(this.connectionDetails.getUsername());
			String password = this.connectionDetails.getPassword();
			if (password != null) {
				config.setPassword(ValkeyPassword.of(password));
			}
			config.setSentinelUsername(this.connectionDetails.getSentinel().getUsername());
			String sentinelPassword = this.connectionDetails.getSentinel().getPassword();
			if (sentinelPassword != null) {
				config.setSentinelPassword(ValkeyPassword.of(sentinelPassword));
			}
			config.setDatabase(this.connectionDetails.getSentinel().getDatabase());
			return config;
		}
		return null;
	}

	/**
	 * Create a {@link ValkeyClusterConfiguration} if necessary.
	 * @return {@literal null} if no cluster settings are set.
	 */
	protected final @Nullable ValkeyClusterConfiguration getClusterConfiguration() {
		if (this.clusterConfiguration != null) {
			return this.clusterConfiguration;
		}
		ValkeyProperties.Cluster clusterProperties = this.properties.getCluster();
		if (this.connectionDetails.getCluster() != null) {
			ValkeyClusterConfiguration config = new ValkeyClusterConfiguration();
			config.setClusterNodes(getNodes(this.connectionDetails.getCluster()));
			if (clusterProperties != null && clusterProperties.getMaxRedirects() != null) {
				config.setMaxRedirects(clusterProperties.getMaxRedirects());
			}
			config.setUsername(this.connectionDetails.getUsername());
			String password = this.connectionDetails.getPassword();
			if (password != null) {
				config.setPassword(ValkeyPassword.of(password));
			}
			return config;
		}
		return null;
	}

	protected final @Nullable ValkeyStaticMasterReplicaConfiguration getMasterReplicaConfiguration() {
		if (this.masterReplicaConfiguration != null) {
			return this.masterReplicaConfiguration;
		}
		if (this.connectionDetails.getMasterReplica() != null) {
			List<Node> nodes = this.connectionDetails.getMasterReplica().getNodes();
			Assert.state(!nodes.isEmpty(), "At least one node is required for master-replica configuration");
			ValkeyStaticMasterReplicaConfiguration config = new ValkeyStaticMasterReplicaConfiguration(
					nodes.get(0).host(), nodes.get(0).port());
			nodes.stream().skip(1).forEach((node) -> config.addNode(node.host(), node.port()));
			config.setUsername(this.connectionDetails.getUsername());
			String password = this.connectionDetails.getPassword();
			if (password != null) {
				config.setPassword(ValkeyPassword.of(password));
			}
			config.setDatabase(this.connectionDetails.getMasterReplica().getDatabase());
			return config;
		}
		return null;
	}

	private List<ValkeyNode> getNodes(Cluster cluster) {
		return cluster.getNodes().stream().map(this::asValkeyNode).toList();
	}

	private ValkeyNode asValkeyNode(Node node) {
		return new ValkeyNode(node.host(), node.port());
	}

	protected final ValkeyProperties getProperties() {
		return this.properties;
	}

	protected @Nullable SslBundle getSslBundle() {
		return this.connectionDetails.getSslBundle();
	}

	protected final boolean isSslEnabled() {
		return getProperties().getSsl().isEnabled();
	}

	protected final boolean urlUsesSsl(String url) {
		return ValkeyUrl.of(url).useSsl();
	}

	protected boolean isPoolEnabled(Pool pool) {
		Boolean enabled = pool.getEnabled();
		return (enabled != null) ? enabled : COMMONS_POOL2_AVAILABLE;
	}

	private List<ValkeyNode> createSentinels(Sentinel sentinel) {
		List<ValkeyNode> nodes = new ArrayList<>();
		for (Node node : sentinel.getNodes()) {
			nodes.add(asValkeyNode(node));
		}
		return nodes;
	}

	protected final ValkeyConnectionDetails getConnectionDetails() {
		return this.connectionDetails;
	}

	private Mode determineMode() {
		if (getSentinelConfig() != null) {
			return Mode.SENTINEL;
		}
		if (getClusterConfiguration() != null) {
			return Mode.CLUSTER;
		}
		if (getMasterReplicaConfiguration() != null) {
			return Mode.MASTER_REPLICA;
		}
		return Mode.STANDALONE;
	}

	enum Mode {

		STANDALONE, CLUSTER, MASTER_REPLICA, SENTINEL

	}

}
