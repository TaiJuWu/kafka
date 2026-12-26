/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.kafka.server;

import kafka.server.ControllerServer;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.metrics.KafkaMetric;
import org.apache.kafka.common.network.ListenerName;
import org.apache.kafka.common.test.KafkaClusterTestKit;
import org.apache.kafka.common.test.TestKitNodes;
import org.apache.kafka.network.SocketServerConfigs;
import org.apache.kafka.raft.MetadataLogConfig;
import org.apache.kafka.raft.QuorumConfig;
import org.apache.kafka.raft.RaftLog;
import org.apache.kafka.server.common.OffsetAndEpoch;
import org.apache.kafka.test.TestUtils;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.apache.kafka.test.TestUtils.retryOnExceptionWithTimeout;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("integration")
public class SnapshotOfNewerEpochIntegrationTest {

    private static Set<Integer> voters(Admin admin) throws Exception {
        return admin.describeMetadataQuorum().quorumInfo().get().voters().stream()
            .map(v -> v.replicaId())
            .collect(Collectors.toSet());
    }

    private static RaftLog raftLog(ControllerServer controller) {
        return controller.sharedServer().raftManager().raftLog();
    }

    private static double numVoters(ControllerServer controller) {
        for (Map.Entry<org.apache.kafka.common.MetricName, KafkaMetric> e : controller.sharedServer().metrics().metrics().entrySet()) {
            if (e.getKey().name().equals("number-of-voters") && e.getKey().group().equals("raft-metrics")) {
                return ((Number) e.getValue().metricValue()).doubleValue();
            }
        }
        throw new AssertionError("number-of-voters not found");
    }

    @SuppressWarnings("unchecked")
    private static void restart(ControllerServer controller, int port) {
        // Reuse the port, the voter endpoints in the log point to it.
        var config = controller.sharedServer().controllerConfig().props();
        ((Map<String, String>) config).put(SocketServerConfigs.LISTENERS_CONFIG, "CONTROLLER://localhost:" + port);
        // Only the old leader needs a long fetch timeout, a restarted follower waits for it before an election
        ((Map<String, String>) config).put(QuorumConfig.QUORUM_FETCH_TIMEOUT_MS_CONFIG, "2000");
        controller.sharedServer().controllerConfig().updateCurrentConfig(config);
        // Shutting down disables snapshots for good, a restarted process would start with them enabled
        try {
            var field = controller.sharedServer().getClass().getDeclaredField("snapshotsDisabledReason");
            field.setAccessible(true);
            ((java.util.concurrent.atomic.AtomicReference<String>) field.get(controller.sharedServer())).set(null);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        controller.startup();
    }

    private static int port(ControllerServer controller) {
        return controller.socketServer().boundPort(
            ListenerName.normalised(controller.config().controllerListeners().get(0).listener()));
    }

    @Test
    @Timeout(600)
    public void testRejoiningLeaderLoadsSnapshotOfNewerEpoch() throws Exception {
        final var nodes = new TestKitNodes.Builder().
            setNumBrokerNodes(0).
            setNumControllerNodes(3).
            build();

        final Map<Integer, Uuid> initialVoters = new HashMap<>();
        for (final var controllerNode : nodes.controllerNodes().values()) {
            initialVoters.put(controllerNode.id(), controllerNode.metadataDirectoryId());
        }

        try (KafkaClusterTestKit cluster = new KafkaClusterTestKit.Builder(nodes).
            setInitialVoterSet(initialVoters).
            // Keep the leader from resigning while its followers are down
            setConfigProp(QuorumConfig.QUORUM_FETCH_TIMEOUT_MS_CONFIG, 300_000).
            // Snapshot often, and keep only the latest snapshot as a metadata log over the retention size does
            setConfigProp(MetadataLogConfig.METADATA_SNAPSHOT_MAX_INTERVAL_MS_CONFIG, 1_000).
            setConfigProp(MetadataLogConfig.METADATA_MAX_RETENTION_BYTES_CONFIG, 1).
            build()
        ) {
            cluster.format();
            cluster.startup();
            int oldLeader;
            int oldEpoch;
            long oldLeaderEndOffset;
            int follower1;
            int follower2;
            Map<Integer, Integer> ports = new HashMap<>();
            try (var admin = cluster.admin(Map.of(), true)) {
                retryOnExceptionWithTimeout(30_000, 10, () ->
                    assertEquals(Set.of(3000, 3001, 3002), voters(admin)));
                oldLeader = admin.describeMetadataQuorum().quorumInfo().get().leaderId();
                List<Integer> followers = initialVoters.keySet().stream().filter(id -> id != oldLeader).sorted().toList();
                follower1 = followers.get(0);
                follower2 = followers.get(1);
                cluster.controllers().forEach((id, c) -> ports.put(id, port(c)));
                ControllerServer leader = cluster.controllers().get(oldLeader);
                oldEpoch = leader.sharedServer().raftManager().client().leaderAndEpoch().epoch();

                // The followers are down, so nothing the leader appends from now on is committed
                cluster.controllers().get(follower1).shutdown();
                cluster.controllers().get(follower2).shutdown();
                admin.removeRaftVoter(follower2, initialVoters.get(follower2));
                TestUtils.waitForCondition(() -> numVoters(leader) == 2, 30_000, "The leader did not apply the voter removal");

                // Append a long uncommitted tail, the leader appends a NoOpRecord every 500ms
                long before = raftLog(leader).endOffset().offset();
                TestUtils.waitForCondition(() -> raftLog(leader).endOffset().offset() >= before + 400, 300_000,
                    () -> "The leader appended " + (raftLog(leader).endOffset().offset() - before) + " records");
                oldLeaderEndOffset = raftLog(leader).endOffset().offset();
                System.out.println("[c5] oldLeader=" + oldLeader + " oldEpoch=" + oldEpoch + " voters=" + numVoters(leader) +
                    " endOffset=" + oldLeaderEndOffset + " highWatermark=" + raftLog(leader).highWatermark().offset());
            }
            cluster.controllers().get(oldLeader).shutdown();

            // The followers elect a new leader, which snapshots and deletes the log of the old epoch
            restart(cluster.controllers().get(follower1), ports.get(follower1));
            restart(cluster.controllers().get(follower2), ports.get(follower2));
            TestUtils.waitForCondition(() -> cluster.controllers().get(follower1).controller().isActive() ||
                cluster.controllers().get(follower2).controller().isActive(), 120_000, "No new leader");
            ControllerServer newLeader = cluster.controllers().get(follower1).controller().isActive() ?
                cluster.controllers().get(follower1) : cluster.controllers().get(follower2);
            TestUtils.waitForCondition(() -> raftLog(newLeader).earliestSnapshotId().map(OffsetAndEpoch::epoch).orElse(0) > oldEpoch &&
                    raftLog(newLeader).startOffset() > 0,
                180_000, () -> "The new leader still has snapshot " + raftLog(newLeader).earliestSnapshotId() +
                    " and log start " + raftLog(newLeader).startOffset());
            OffsetAndEpoch latestSnapshot = raftLog(newLeader).latestSnapshotId().orElseThrow();
            System.out.println("[c5] newLeader=" + newLeader.config().nodeId() + " voters=" + numVoters(newLeader) +
                " earliestSnapshot=" + raftLog(newLeader).earliestSnapshotId() + " latestSnapshot=" + latestSnapshot +
                " logStart=" + raftLog(newLeader).startOffset() + " endOffset=" + raftLog(newLeader).endOffset().offset());
            assertTrue(latestSnapshot.offset() < oldLeaderEndOffset,
                "The latest snapshot " + latestSnapshot + " is not before the old leader's end offset " + oldLeaderEndOffset);

            // The old leader comes back and downloads the latest snapshot, which ends before its log end offset
            ControllerServer rejoined = cluster.controllers().get(oldLeader);
            restart(rejoined, ports.get(oldLeader));
            TestUtils.waitForCondition(() -> raftLog(rejoined).startOffset() >= latestSnapshot.offset() &&
                    raftLog(rejoined).highWatermark().offset() >= raftLog(newLeader).highWatermark().offset() - 5,
                120_000, () -> "The old leader did not catch up: log start " + raftLog(rejoined).startOffset() +
                    " high watermark " + raftLog(rejoined).highWatermark().offset());
            System.out.println("[c5] rejoined logStart=" + raftLog(rejoined).startOffset() + " endOffset=" +
                raftLog(rejoined).endOffset().offset() + " voters=" + numVoters(rejoined) + " newLeaderVoters=" + numVoters(newLeader));

            double votersAfterRejoin = numVoters(rejoined);
            long downloadedSnapshot = raftLog(rejoined).latestSnapshotId().map(OffsetAndEpoch::offset).orElse(0L);

            // The old leader writes its own snapshot, then restarts from it
            TestUtils.waitForCondition(() -> raftLog(rejoined).latestSnapshotId().map(OffsetAndEpoch::offset).orElse(0L) > downloadedSnapshot,
                120_000, () -> "The old leader did not write a snapshot, latest is " + raftLog(rejoined).latestSnapshotId());
            OffsetAndEpoch ownSnapshot = raftLog(rejoined).latestSnapshotId().orElseThrow();
            rejoined.shutdown();
            restart(rejoined, ports.get(oldLeader));
            TestUtils.waitForCondition(() -> raftLog(rejoined).highWatermark().offset() >= raftLog(newLeader).highWatermark().offset() - 5,
                120_000, () -> "The old leader did not catch up after the restart");
            double votersAfterRestart = numVoters(rejoined);
            System.out.println("[c5] downloadedSnapshot=" + downloadedSnapshot + " ownSnapshot=" + ownSnapshot + " votersAfterRejoin=" + votersAfterRejoin +
                " votersAfterRestart=" + votersAfterRestart + " logStart=" + raftLog(rejoined).startOffset() +
                " endOffset=" + raftLog(rejoined).endOffset().offset() + " newLeaderVoters=" + numVoters(newLeader));

            // The voter removal was never committed, so all three controllers are still voters
            assertEquals(3.0, numVoters(newLeader));
            assertEquals(List.of(3.0, 3.0), List.of(votersAfterRejoin, votersAfterRestart),
                "The number of voters of the old leader after it rejoins and after it restarts from its own snapshot");
        }
    }
}
