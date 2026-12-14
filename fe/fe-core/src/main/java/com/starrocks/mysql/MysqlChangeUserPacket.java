// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

package com.starrocks.mysql;

import com.google.common.collect.Maps;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.Map;

// MySQL protocol change user packet, which contain authenticate information.
public class MysqlChangeUserPacket extends MysqlPacket {
    private int characterSet;
    private String userName;
    private byte[] authResponse;
    private String database;
    private String pluginName;
    private MysqlCapability capability;
    private Map<String, String> connectAttributes;

    public MysqlChangeUserPacket(MysqlCapability capability) {
        this.capability = capability;
    }

    public String getUser() {
        return userName;
    }

    /** The auth plugin the client says these bytes are framed for; may be null on old clients. */
    public String getPluginName() {
        return pluginName;
    }

    public byte[] getAuthResponse() {
        return authResponse;
    }

    public String getDb() {
        return database;
    }

    public Map<String, String> getConnectAttributes() {
        return connectAttributes;
    }

    @Override
    public boolean readFrom(ByteBuffer buffer) {
        // protocol refer to: https://dev.mysql.com/doc/dev/mysql-server/latest/page_protocol_com_change_user.html
        if (2 > buffer.limit() || MysqlCommand.COM_CHANGE_USER.getCommandCode() != buffer.get(0)) {
            return false;
        }
        buffer.position(1);
        try {
            return readFields(buffer);
        } catch (BufferUnderflowException e) {
            // a field runs past the end of the packet
            return false;
        }
    }

    private boolean readFields(ByteBuffer buffer) {
        userName = new String(MysqlCodec.readNulTerminateString(buffer));
        if (1 > buffer.remaining()) {
            return false;
        }
        // parse the password with the capability previously set on connecting
        // Its length stays length-encoded, as earlier releases read it. Connector/Python's pure-Python implementation
        // sends it that way, while the C client and Connector/J send one byte. Both forms agree up to 250 bytes.
        if (capability.isPluginAuthDataLengthEncoded()) {
            authResponse = readLengthEncodedField(buffer);
        } else if (capability.isSecureConnection()) {
            int len = MysqlCodec.readInt1(buffer);
            authResponse = readField(buffer, len);
        } else {
            authResponse = MysqlCodec.readNulTerminateString(buffer);
        }
        // parse database name
        if (0 < buffer.remaining()) {
            database = new String(MysqlCodec.readNulTerminateString(buffer));
        }
        if (2 > buffer.remaining()) {
            return false;
        }
        characterSet = MysqlCodec.readInt2(buffer);
        // plugin name to plugin
        if (0 < buffer.remaining() && capability.isPluginAuth()) {
            pluginName = new String(MysqlCodec.readNulTerminateString(buffer));
        }
        // attribute map, no use now.
        if (0 < buffer.remaining() && capability.isConnectAttrs()) {
            connectAttributes = Maps.newHashMap();
            long connectionAttributesLength = readLength(buffer);
            int connAttrBeginPos = buffer.position();
            while (buffer.position() < connAttrBeginPos + connectionAttributesLength) {
                String key = new String(readLengthEncodedField(buffer));
                String value = new String(readLengthEncodedField(buffer));
                connectAttributes.put(key, value);
            }
        }
        return true;
    }

    // A length-encoded integer. The NULL marker 0xfb, which no length in this packet may carry, counts as a field
    // that runs past the end of the packet.
    private static long readLength(ByteBuffer buffer) {
        if (buffer.hasRemaining() && (buffer.get(buffer.position()) & 0xff) == 0xfb) {
            throw new BufferUnderflowException();
        }
        return MysqlCodec.readVInt(buffer);
    }

    // A length-encoded field, whose length has to fit in the rest of the packet.
    private static byte[] readLengthEncodedField(ByteBuffer buffer) {
        return readField(buffer, readLength(buffer));
    }

    private static byte[] readField(ByteBuffer buffer, long length) {
        if (length < 0 || length > buffer.remaining()) {
            throw new BufferUnderflowException();
        }
        return MysqlCodec.readFixedString(buffer, (int) length);
    }

    @Override
    public void writeTo(MysqlSerializer serializer) {

    }
}
