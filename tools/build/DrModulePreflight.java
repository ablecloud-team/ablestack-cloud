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

import java.io.DataInputStream;
import java.io.IOException;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/** Checks staged DR classes and the installed DB using the installed Java runtime. */
public class DrModulePreflight {
    private final Map<String, Class<?>> classes = new HashMap<>();

    private Class<?> load(String internalName) {
        return classes.computeIfAbsent(internalName, name -> {
            try {
                return Class.forName(name.replace('/', '.'), false, getClass().getClassLoader());
            } catch (ClassNotFoundException | LinkageError failure) {
                throw new IllegalStateException("MISSING_CLASS " + name, failure);
            }
        });
    }

    private void checkBytecode(Path file) throws IOException {
        try (var input = new DataInputStream(Files.newInputStream(file))) {
            if (input.readInt() != 0xcafebabe) {
                throw new IOException("Invalid class file " + file);
            }
            input.skipNBytes(4);
            int poolSize = input.readUnsignedShort();
            int[] tag = new int[poolSize];
            int[][] refs = new int[poolSize][];
            String[] text = new String[poolSize];
            for (int i = 1; i < poolSize; i++) {
                tag[i] = input.readUnsignedByte();
                switch (tag[i]) {
                    case 1 -> text[i] = input.readUTF();
                    case 3, 4 -> input.skipNBytes(4);
                    case 5, 6 -> {
                        input.skipNBytes(8);
                        i++;
                    }
                    case 7, 8, 16, 19, 20 -> refs[i] = new int[]{input.readUnsignedShort()};
                    case 9, 10, 11, 12, 17, 18 -> refs[i] = new int[]{input.readUnsignedShort(), input.readUnsignedShort()};
                    case 15 -> input.skipNBytes(3);
                    default -> throw new IOException("Unsupported class constant " + tag[i] + " in " + file);
                }
            }
            for (int i = 1; i < poolSize; i++) {
                if (tag[i] == 7) {
                    load(text[refs[i][0]]);
                }
                if (tag[i] >= 9 && tag[i] <= 11) {
                    String owner = text[refs[refs[i][0]][0]];
                    if (owner.startsWith("com/cloud/") || owner.startsWith("org/apache/cloudstack/")) {
                        int[] nameAndType = refs[refs[i][1]];
                        String name = text[nameAndType[0]];
                        String signature = text[nameAndType[1]];
                        if (!hasMember(load(owner), name, signature, tag[i] == 9, new HashSet<>())) {
                            throw new IllegalStateException("MISSING_MEMBER " + owner + "." + name + signature);
                        }
                    }
                }
            }
        }
    }

    private boolean hasMember(Class<?> owner, String name, String signature, boolean field, Set<Class<?>> checked) {
        if (owner == null || !checked.add(owner)) {
            return false;
        }
        if (field) {
            for (var candidate : owner.getDeclaredFields()) {
                if (candidate.getName().equals(name) && candidate.getType().descriptorString().equals(signature)) {
                    return true;
                }
            }
        } else if (name.equals("<init>")) {
            for (var candidate : owner.getDeclaredConstructors()) {
                if (MethodType.methodType(void.class, candidate.getParameterTypes()).descriptorString().equals(signature)) {
                    return true;
                }
            }
            return false;
        } else {
            for (var candidate : owner.getDeclaredMethods()) {
                String descriptor = MethodType.methodType(candidate.getReturnType(), candidate.getParameterTypes()).descriptorString();
                if (candidate.getName().equals(name) && descriptor.equals(signature)) {
                    return true;
                }
            }
        }
        if (hasMember(owner.getSuperclass(), name, signature, field, checked)) {
            return true;
        }
        for (Class<?> parent : owner.getInterfaces()) {
            if (hasMember(parent, name, signature, field, checked)) {
                return true;
            }
        }
        return !field && owner.isInterface() && hasMember(Object.class, name, signature, false, checked);
    }

    private void checkSchema(Path config, List<String> schema) throws Exception {
        if (schema.isEmpty()) {
            return;
        }
        Properties props = new Properties();
        try (var input = Files.newInputStream(config.resolve("db.properties"))) {
            props.load(input);
        }
        String password = props.getProperty("db.cloud.password");
        if (password.startsWith("ENC(") && password.endsWith(")")) {
            String encryptionType = props.getProperty("db.cloud.encryption.type");
            String key = switch (encryptionType) {
                case "file" -> Files.readAllLines(config.resolve("key")).get(0);
                case "env" -> System.getenv("CLOUD_SECRET_KEY");
                default -> throw new IllegalStateException("Unsupported DB secret source for read-only preflight");
            };
            if (key == null || key.isBlank()) {
                throw new IllegalStateException("Database secret is unavailable to preflight");
            }
            var encryption = load("com/cloud/utils/crypt/CloudStackEncryptor");
            Object encryptor = encryption.getConstructor(String.class, String.class, Class.class)
                    .newInstance(key, null, getClass());
            password = (String) encryption.getMethod("decrypt", String.class).invoke(encryptor,
                    password.substring(4, password.length() - 1));
        }
        String host = props.getProperty("db.cloud.host");
        if (!Set.of("localhost", "127.0.0.1", "::1").contains(host)) {
            throw new IllegalStateException("Schema check requires the local management database");
        }
        String url = "jdbc:mysql://" + (host.contains(":") ? "[" + host + "]" : host)
                + ":" + props.getProperty("db.cloud.port", "13306") + "/" + props.getProperty("db.cloud.name");
        try (var connection = DriverManager.getConnection(url, props.getProperty("db.cloud.username"), password)) {
            connection.setReadOnly(true);
            try (var query = connection.prepareStatement("SELECT 1 FROM information_schema.COLUMNS"
                    + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?")) {
                for (String requirement : schema) {
                    String[] names = requirement.split("\\.", 2);
                    query.setString(1, names[0]);
                    query.setString(2, names[1]);
                    try (var rows = query.executeQuery()) {
                        if (!rows.next()) {
                            throw new IllegalStateException("MISSING_SCHEMA " + requirement);
                        }
                    }
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var validator = new DrModulePreflight();
        for (String name : Files.readAllLines(Path.of(args[0]))) {
            validator.load(name);
        }
        for (String file : Files.readAllLines(Path.of(args[1]))) {
            validator.checkBytecode(Path.of(file));
        }
        validator.checkSchema(Path.of(args[2]), Files.readAllLines(Path.of(args[3])));
        System.out.println("PASS installed classes, linked Cloud members and DR schema");
    }
}
