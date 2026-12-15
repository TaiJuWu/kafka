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
package org.apache.kafka.clients.admin;

import org.apache.kafka.common.annotation.InterfaceAudience;

import java.util.Arrays;

/**
 * The replicas that {@link Admin#deleteRecords} waits for before it completes. Every mode advances the leader's log
 * start offset first; the modes differ in which followers must have advanced theirs.
 */
@InterfaceAudience.Public
public enum DeleteRecordsAcks {
    /**
     * Wait for every replica on an alive broker, whether or not it is in the ISR. This is the default.
     */
    ALL_LIVE_REPLICAS((byte) 0),

    /**
     * Wait for the in-sync replicas, like a produce request with acks=all. The deletion fails with
     * {@link org.apache.kafka.common.errors.NotEnoughReplicasException} if the ISR is smaller than
     * min.insync.replicas. The deletion survives a clean leader election.
     */
    IN_SYNC_REPLICAS((byte) 1),

    /**
     * Wait only for the leader. The deleted records can become readable again if the leader fails before the
     * followers have advanced their log start offsets.
     */
    LEADER((byte) 2);

    private final byte id;

    DeleteRecordsAcks(byte id) {
        this.id = id;
    }

    public byte id() {
        return id;
    }

    public static DeleteRecordsAcks forId(byte id) {
        return Arrays.stream(values()).filter(acks -> acks.id == id).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unknown DeleteRecords acks " + id));
    }
}
