/*
 * Copyright 2024-2026 the original author or authors.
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
package com.alibaba.cloud.ai.graph.serializer.check_point;

import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;
import com.alibaba.cloud.ai.graph.serializer.std.NullableObjectSerializer;

import java.io.IOException;
import java.io.ObjectInput;
import java.io.ObjectOutput;

public class CheckPointSerializer implements NullableObjectSerializer<Checkpoint> {

	// Published checkpoints use 0 or 1 for the nullable node ID.
	private static final int VERSIONED_NODE_ID = 2;

	final StateSerializer stateSerializer;

	public CheckPointSerializer(StateSerializer stateSerializer) {
		this.stateSerializer = stateSerializer;
	}

	@Override
	public void write(Checkpoint object, ObjectOutput out) throws IOException {
		out.writeUTF(object.getId());
		out.writeByte(VERSIONED_NODE_ID);
		out.writeUTF(object.getNodeId());
		writeNullableUTF(object.getNextNodeId(), out);
		stateSerializer.writeData(object.stateForStorage(), out);
	}

	/** Uses the exact checkpoint record layout read by the published saver. */
	public void writeBare(Checkpoint checkpoint, ObjectOutput out) throws IOException {
		var state = checkpoint.bareStateForStorage();
		out.writeUTF(checkpoint.getId());
		writeNullableUTF(checkpoint.getNodeId(), out);
		writeNullableUTF(checkpoint.getNextNodeId(), out);
		stateSerializer.writeData(state, out);
	}

	/**
	 * Writes the record in the requested storage layout: the published bare layout when
	 * {@code bareFormat} is set, the versioned layout otherwise. Both are readable by
	 * {@link #read}.
	 */
	public void write(Checkpoint checkpoint, ObjectOutput out, boolean bareFormat) throws IOException {
		if (bareFormat) {
			writeBare(checkpoint, out);
			return;
		}
		write(checkpoint, out);
	}

	/** Returns whether the given record node tag denotes the versioned storage layout. */
	public static boolean isVersionedNodeTag(int nodeTag) {
		return nodeTag == VERSIONED_NODE_ID;
	}

	@Override
	public Checkpoint read(ObjectInput in) throws IOException, ClassNotFoundException {
		var id = in.readUTF();
		int nodeTag = in.readUnsignedByte();
		if (nodeTag > VERSIONED_NODE_ID) {
			throw new IOException("Invalid checkpoint node tag: " + nodeTag);
		}
		var checkpoint = Checkpoint.builder()
			.id(id)
			.nodeId(nodeTag == 0 ? null : in.readUTF())
			.nextNodeId(readNullableUTF(in).orElse(null));
		var data = stateSerializer.readData(in);
		return (nodeTag == VERSIONED_NODE_ID ? checkpoint.stateFromVersionedStorage(data) : checkpoint.state(data)).build();
	}

}
