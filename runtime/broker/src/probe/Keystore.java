package probe;

import android.hardware.security.keymint.Algorithm;
import android.hardware.security.keymint.BlockMode;
import android.hardware.security.keymint.Digest;
import android.hardware.security.keymint.EcCurve;
import android.hardware.security.keymint.KeyOrigin;
import android.hardware.security.keymint.KeyParameter;
import android.hardware.security.keymint.KeyParameterValue;
import android.hardware.security.keymint.KeyPurpose;
import android.hardware.security.keymint.PaddingMode;
import android.hardware.security.keymint.SecurityLevel;
import android.hardware.security.keymint.Tag;
import android.os.Binder;
import android.os.Parcel;
import android.os.ServiceSpecificException;
import android.security.keymaster.KeymasterDefs;
import android.system.keystore2.Authorization;
import android.system.keystore2.CreateOperationResponse;
import android.system.keystore2.Domain;
import android.system.keystore2.EphemeralStorageKeyResponse;
import android.system.keystore2.IKeystoreOperation;
import android.system.keystore2.IKeystoreSecurityLevel;
import android.system.keystore2.IKeystoreService;
import android.system.keystore2.KeyDescriptor;
import android.system.keystore2.KeyEntryResponse;
import android.system.keystore2.KeyMetadata;
import android.system.keystore2.KeyParameters;
import android.system.keystore2.ResponseCode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

/**
 * Keystore 2 ("android.system.keystore2.IKeystoreService/default") with a software KeyMint, so the unchanged
 * AndroidKeyStore provider of the framework works in apps (KeyStore2 -> this service, as keystore2 -> KeyMint on a device).
 * Keys live only here: an app gets key descriptors and operation binders, never key material (as with keystore2).
 * - Namespaces as keystore2 for apps: Domain.APP is the calling uid's namespace, Domain.KEY_ID only for the owner;
 *   SELINUX, GRANT and BLOB need keystore permissions apps do not have (PERMISSION_DENIED), so do grants.
 * - Persisted per uid in /data/misc/keystore/UID/ (the broker's data, apps cannot read it), one file per alias.
 * - Security level: keys are software keys and say so (SecurityLevel.SOFTWARE in KeyMetadata/Authorizations);
 *   a TRUSTED_ENVIRONMENT request gets this software level (as keystore2 on a device whose KeyMint is software),
 *   STRONGBOX is HARDWARE_TYPE_UNAVAILABLE.
 * - No attestation: an attestation challenge or attest key is ATTESTATION_KEYS_NOT_PROVISIONED (KeyMint without
 *   provisioned attestation keys); certificates of asymmetric keys are self-signed (or unsigned when the key cannot sign),
 *   with the requested subject, serial and validity, as KeyMint does without attestation.
 * - No lock screen: keys bound to user authentication (USER_SECURE_ID) cannot be used (KEY_USER_NOT_AUTHENTICATED).
 * Crypto: the broker's JCA providers (Conscrypt). Algorithms: AES (ECB/CBC/CTR/GCM, PKCS7/none), HMAC, RSA (sign
 * PKCS#1/PSS/none, decrypt OAEP/PKCS#1/none), EC P-224..P-521 (ECDSA, ECDH). Not built: 3DES, Curve25519, wrapped keys.
 */
final class Keystore extends IKeystoreService.Stub {
    static final String NAME = "android.system.keystore2.IKeystoreService/default";
    static final File ROOT = new File("/data/misc/keystore");
    static final SecureRandom RNG = new SecureRandom();

    static final class Entry {
        int uid; String alias; long id;
        byte[] material;            // AES/HMAC: raw key; RSA/EC: PKCS#8 private key; null: certificate entry
        KeyParameter[] auths = new KeyParameter[0];
        byte[] cert, chain; long mtime;
    }
    final Map<Long, Entry> byId = new HashMap<>();
    final Map<Integer, TreeMap<String, Entry>> byUid = new HashMap<>();
    final Level level = new Level();

    static ServiceSpecificException err(int code, String msg) { return new ServiceSpecificException(code, msg); }

    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws android.os.RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    // stable AIDL: the version this framework was built against
    @Override public int getInterfaceVersion() { return IKeystoreService.VERSION; }
    @Override public String getInterfaceHash() { return IKeystoreService.HASH; }

    // ---- storage ----
    static String hex(String s) {
        StringBuilder b = new StringBuilder();
        for (byte x : s.getBytes(StandardCharsets.UTF_8)) b.append(String.format("%02x", x & 0xff));
        return b.toString();
    }
    synchronized TreeMap<String, Entry> ns(int uid) {
        TreeMap<String, Entry> m = byUid.get(uid);
        if (m != null) return m;
        m = new TreeMap<>(); byUid.put(uid, m);
        File[] fs = new File(ROOT, String.valueOf(uid)).listFiles();
        if (fs != null) for (File f : fs) {
            if (f.getName().startsWith(".")) continue;
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(Files.readAllBytes(f.toPath())))) {
                if (in.readInt() != 1) continue;
                Entry e = new Entry(); e.uid = uid; e.alias = in.readUTF(); e.id = newId(); e.mtime = in.readLong();
                e.material = blob(in); e.cert = blob(in); e.chain = blob(in);
                byte[] a = blob(in);
                Parcel p = Parcel.obtain();
                try { p.unmarshall(a, 0, a.length); p.setDataPosition(0); e.auths = p.createTypedArray(KeyParameter.CREATOR); } finally { p.recycle(); }
                m.put(e.alias, e); byId.put(e.id, e);
            } catch (IOException | RuntimeException x) { D.log("keystore: unreadable " + f + ": " + x); }
        }
        return m;
    }
    static byte[] blob(DataInputStream in) throws IOException {
        int n = in.readInt(); if (n < 0) return null;
        byte[] b = new byte[n]; in.readFully(b); return b;
    }
    static void blob(DataOutputStream o, byte[] b) throws IOException { o.writeInt(b == null ? -1 : b.length); if (b != null) o.write(b); }
    long newId() { long id; do id = RNG.nextLong(); while (id == 0 || byId.containsKey(id)); return id; }

    synchronized void store(Entry e) {
        e.mtime = System.currentTimeMillis();
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            DataOutputStream o = new DataOutputStream(bo);
            o.writeInt(1); o.writeUTF(e.alias); o.writeLong(e.mtime); blob(o, e.material); blob(o, e.cert); blob(o, e.chain);
            Parcel p = Parcel.obtain();
            try { p.writeTypedArray(e.auths, 0); blob(o, p.marshall()); } finally { p.recycle(); }
            File dir = new File(ROOT, String.valueOf(e.uid)); dir.mkdirs();
            File tmp = new File(dir, ".tmp"), f = new File(dir, hex(e.alias));
            // key material: only the broker's user may read it (keystore2 keeps its database 0600 in /data/misc/keystore)
            android.system.Os.chmod(ROOT.getPath(), 0700); android.system.Os.chmod(dir.getPath(), 0700);
            java.io.FileDescriptor fd = android.system.Os.open(tmp.getPath(),
                    android.system.OsConstants.O_WRONLY | android.system.OsConstants.O_CREAT | android.system.OsConstants.O_TRUNC, 0600);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(fd)) {
                android.system.Os.fchmod(fd, 0600);   // also a .tmp left over from an older broker
                out.write(bo.toByteArray());
            }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | android.system.ErrnoException x) { throw err(ResponseCode.SYSTEM_ERROR, "keystore: cannot store: " + x); }
        Entry old = ns(e.uid).put(e.alias, e);
        if (old != null && old != e) byId.remove(old.id);
        byId.put(e.id, e);
    }
    /** Package removed (keystore2 onUidRemoved via the PackageManager's uninstall): the uid's keys and their files. */
    synchronized void forgetUid(int uid) {
        TreeMap<String, Entry> m = byUid.remove(uid);
        if (m != null) for (Entry e : m.values()) byId.remove(e.id);
        File dir = new File(ROOT, String.valueOf(uid));
        File[] l = dir.listFiles();
        if (l != null) for (File f : l) f.delete();
        dir.delete();
    }
    synchronized void remove(Entry e) {
        new File(new File(ROOT, String.valueOf(e.uid)), hex(e.alias)).delete();
        ns(e.uid).remove(e.alias); byId.remove(e.id);
    }

    /** The calling uid's alias for a new or replaced key: only Domain.APP in its own namespace (-1 = own, as keystore2). */
    static String ownAlias(KeyDescriptor k) {
        if (k == null || k.domain != Domain.APP) throw err(ResponseCode.PERMISSION_DENIED, "keystore: only Domain.APP");
        if (k.nspace != -1 && k.nspace != Binder.getCallingUid()) throw err(ResponseCode.PERMISSION_DENIED, "keystore: foreign namespace");
        if (k.alias == null) throw err(ResponseCode.INVALID_ARGUMENT, "keystore: alias missing");
        return k.alias;
    }
    synchronized Entry find(KeyDescriptor k) {
        int uid = Binder.getCallingUid();
        if (k == null) throw err(ResponseCode.INVALID_ARGUMENT, "keystore: no key");
        Entry e;
        if (k.domain == Domain.KEY_ID) {
            e = byId.get(k.nspace);
            if (e != null && e.uid != uid) throw err(ResponseCode.PERMISSION_DENIED, "keystore: not the key's owner");
        } else e = ns(uid).get(ownAlias(k));
        if (e == null) throw err(ResponseCode.KEY_NOT_FOUND, "keystore: key not found");
        return e;
    }

    KeyMetadata metadata(Entry e) {
        KeyMetadata m = new KeyMetadata();
        m.key = new KeyDescriptor(); m.key.domain = Domain.KEY_ID; m.key.nspace = e.id; m.key.alias = null;
        m.keySecurityLevel = SecurityLevel.SOFTWARE;
        m.authorizations = new Authorization[e.auths.length];
        for (int i = 0; i < e.auths.length; i++) {
            m.authorizations[i] = new Authorization(); m.authorizations[i].securityLevel = SecurityLevel.SOFTWARE; m.authorizations[i].keyParameter = e.auths[i];
        }
        m.certificate = e.cert; m.certificateChain = e.chain; m.modificationTimeMs = e.mtime;
        return m;
    }

    // ---- IKeystoreService ----
    public IKeystoreSecurityLevel getSecurityLevel(int sl) {
        Broker.who("keystore2.getSecurityLevel");
        if (sl == SecurityLevel.STRONGBOX) throw err(KeymasterDefs.KM_ERROR_HARDWARE_TYPE_UNAVAILABLE, "keystore: no StrongBox");
        if (sl != SecurityLevel.TRUSTED_ENVIRONMENT && sl != SecurityLevel.SOFTWARE) throw err(ResponseCode.INVALID_ARGUMENT, "keystore: security level " + sl);
        return level;
    }
    public KeyEntryResponse getKeyEntry(KeyDescriptor k) {
        Broker.who("keystore2.getKeyEntry");
        Entry e = find(k);
        KeyEntryResponse r = new KeyEntryResponse();
        r.iSecurityLevel = e.material != null ? level : null;
        r.metadata = metadata(e);
        return r;
    }
    public void updateSubcomponent(KeyDescriptor k, byte[] publicCert, byte[] chain) {
        Broker.who("keystore2.updateSubcomponent");
        Entry e;
        synchronized (this) {
            try { e = find(k); }
            catch (ServiceSpecificException x) {
                // keystore2: without a key, a certificate chain alone makes a certificate entry
                if (x.errorCode != ResponseCode.KEY_NOT_FOUND || publicCert != null || chain == null) throw x;
                e = new Entry(); e.uid = Binder.getCallingUid(); e.alias = ownAlias(k); e.id = newId();
            }
            if (e.material == null && publicCert != null) throw err(ResponseCode.INVALID_ARGUMENT, "keystore: certificate entry");
            if (e.material != null) e.cert = publicCert;
            e.chain = chain;
            if (e.material == null && chain == null) { remove(e); return; }
            store(e);
        }
    }
    public KeyDescriptor[] listEntries(int domain, long nspace) { return listEntriesBatched(domain, nspace, null); }
    public synchronized KeyDescriptor[] listEntriesBatched(int domain, long nspace, String after) {
        Broker.who("keystore2.listEntries");
        int uid = Binder.getCallingUid();
        if (domain != Domain.APP || (nspace != -1 && nspace != uid)) throw err(ResponseCode.PERMISSION_DENIED, "keystore: only the own namespace");
        List<KeyDescriptor> l = new ArrayList<>();
        for (String a : (after == null ? ns(uid) : ns(uid).tailMap(after, false)).keySet()) {
            KeyDescriptor d = new KeyDescriptor(); d.domain = Domain.APP; d.nspace = uid; d.alias = a; l.add(d);
            if (l.size() == 1000) break;   // keystore2's batch limit is by binder size; one batch is enough here
        }
        return l.toArray(new KeyDescriptor[0]);
    }
    public synchronized int getNumberOfEntries(int domain, long nspace) {
        int uid = Binder.getCallingUid();
        if (domain != Domain.APP || (nspace != -1 && nspace != uid)) throw err(ResponseCode.PERMISSION_DENIED, "keystore: only the own namespace");
        return ns(uid).size();
    }
    public void deleteKey(KeyDescriptor k) { Broker.who("keystore2.deleteKey"); synchronized (this) { remove(find(k)); } }
    public KeyDescriptor grant(KeyDescriptor k, int grantee, int access) { throw err(ResponseCode.PERMISSION_DENIED, "keystore: grants need the grant permission"); }
    public void ungrant(KeyDescriptor k, int grantee) { throw err(ResponseCode.PERMISSION_DENIED, "keystore: grants need the grant permission"); }
    public byte[] getSupplementaryAttestationInfo(int tag) { throw err(ResponseCode.INFO_NOT_AVAILABLE, "keystore: no attestation"); }

    // ---- parameters ----
    static long num(KeyParameterValue v) {
        switch (v.getTag()) {
            case KeyParameterValue.algorithm: return v.getAlgorithm();
            case KeyParameterValue.blockMode: return v.getBlockMode();
            case KeyParameterValue.paddingMode: return v.getPaddingMode();
            case KeyParameterValue.digest: return v.getDigest();
            case KeyParameterValue.ecCurve: return v.getEcCurve();
            case KeyParameterValue.origin: return v.getOrigin();
            case KeyParameterValue.keyPurpose: return v.getKeyPurpose();
            case KeyParameterValue.hardwareAuthenticatorType: return v.getHardwareAuthenticatorType();
            case KeyParameterValue.securityLevel: return v.getSecurityLevel();
            case KeyParameterValue.boolValue: return v.getBoolValue() ? 1 : 0;
            case KeyParameterValue.integer: return v.getInteger() & 0xffffffffL;
            case KeyParameterValue.longInteger: return v.getLongInteger();
            case KeyParameterValue.dateTime: return v.getDateTime();
            default: return 0;
        }
    }
    static boolean has(KeyParameter[] ps, int tag) { for (KeyParameter p : ps) if (p.tag == tag) return true; return false; }
    static boolean has(KeyParameter[] ps, int tag, long v) { for (KeyParameter p : ps) if (p.tag == tag && num(p.value) == v) return true; return false; }
    static Long get(KeyParameter[] ps, int tag) { for (KeyParameter p : ps) if (p.tag == tag) return num(p.value); return null; }
    static byte[] bytes(KeyParameter[] ps, int tag) {
        for (KeyParameter p : ps) if (p.tag == tag && p.value.getTag() == KeyParameterValue.blob) return p.value.getBlob();
        return null;
    }
    static KeyParameter param(int tag, KeyParameterValue v) { KeyParameter p = new KeyParameter(); p.tag = tag; p.value = v; return p; }

    /** Key characteristics as KeyMint returns them: the key's parameters without the generation-only ones, plus origin
     *  and creation time (as keystore2 adds it). */
    static KeyParameter[] characteristics(KeyParameter[] in, int origin) {
        List<KeyParameter> l = new ArrayList<>();
        for (KeyParameter p : in) {
            switch (p.tag) {
                case Tag.ATTESTATION_CHALLENGE: case Tag.ATTESTATION_APPLICATION_ID: case Tag.INCLUDE_UNIQUE_ID:
                case Tag.CERTIFICATE_SERIAL: case Tag.CERTIFICATE_SUBJECT: case Tag.CERTIFICATE_NOT_BEFORE: case Tag.CERTIFICATE_NOT_AFTER:
                case Tag.APPLICATION_ID: case Tag.APPLICATION_DATA: case Tag.CREATION_DATETIME: case Tag.ORIGIN:
                case Tag.NONCE: case Tag.MAC_LENGTH: case Tag.ASSOCIATED_DATA:
                    continue;
                default: l.add(p);
            }
        }
        l.add(param(Tag.ORIGIN, KeyParameterValue.origin(origin)));
        l.add(param(Tag.CREATION_DATETIME, KeyParameterValue.dateTime(System.currentTimeMillis())));
        return l.toArray(new KeyParameter[0]);
    }

    static String curve(long c) {
        switch ((int) c) {
            case EcCurve.P_224: return "secp224r1"; case EcCurve.P_256: return "secp256r1";
            case EcCurve.P_384: return "secp384r1"; case EcCurve.P_521: return "secp521r1";
            default: throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_EC_CURVE, "keystore: EC curve " + c);
        }
    }
    static long curveForSize(long bits) {
        switch ((int) bits) { case 224: return EcCurve.P_224; case 256: return EcCurve.P_256; case 384: return EcCurve.P_384; case 521: return EcCurve.P_521; }
        throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_KEY_SIZE, "keystore: EC key size " + bits);
    }
    static long sizeForCurve(long c) { return c == EcCurve.P_224 ? 224 : c == EcCurve.P_256 ? 256 : c == EcCurve.P_384 ? 384 : 521; }
    static String md(long d) {
        switch ((int) d) {
            case Digest.MD5: return "MD5"; case Digest.SHA1: return "SHA-1"; case Digest.SHA_2_224: return "SHA-224";
            case Digest.SHA_2_256: return "SHA-256"; case Digest.SHA_2_384: return "SHA-384"; case Digest.SHA_2_512: return "SHA-512";
            default: throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_DIGEST, "keystore: digest " + d);
        }
    }
    static String jcaDigest(long d) { return d == Digest.NONE ? "NONE" : md(d).replace("-", ""); }

    // ---- IKeystoreSecurityLevel (the software KeyMint) ----
    final class Level extends IKeystoreSecurityLevel.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws android.os.RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        @Override public int getInterfaceVersion() { return IKeystoreSecurityLevel.VERSION; }
        @Override public String getInterfaceHash() { return IKeystoreSecurityLevel.HASH; }
        public KeyMetadata generateKey(KeyDescriptor k, KeyDescriptor attestKey, KeyParameter[] ps, int flags, byte[] entropy) {
            Broker.who("keystore2.generateKey");
            String alias = ownAlias(k);
            if (attestKey != null || has(ps, Tag.ATTESTATION_CHALLENGE))
                throw err(KeymasterDefs.KM_ERROR_ATTESTATION_KEYS_NOT_PROVISIONED, "keystore: no attestation keys (software KeyMint)");
            Long alg = get(ps, Tag.ALGORITHM), size = get(ps, Tag.KEY_SIZE);
            if (alg == null) throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_ALGORITHM, "keystore: no algorithm");
            List<KeyParameter> extra = new ArrayList<>();
            Entry e = new Entry(); e.uid = Binder.getCallingUid(); e.alias = alias;
            try {
                if (alg == Algorithm.AES || alg == Algorithm.HMAC) {
                    if (size == null || size % 8 != 0 || (alg == Algorithm.AES && size != 128 && size != 192 && size != 256)
                            || (alg == Algorithm.HMAC && (size < 64 || size > 512)))
                        throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_KEY_SIZE, "keystore: key size " + size);
                    if (alg == Algorithm.HMAC && !has(ps, Tag.MIN_MAC_LENGTH)) throw err(KeymasterDefs.KM_ERROR_MISSING_MIN_MAC_LENGTH, "keystore: min MAC length");
                    e.material = new byte[(int) (size / 8)]; RNG.nextBytes(e.material);
                } else if (alg == Algorithm.RSA || alg == Algorithm.EC) {
                    KeyPairGenerator g = KeyPairGenerator.getInstance(alg == Algorithm.RSA ? "RSA" : "EC");
                    if (alg == Algorithm.RSA) {
                        Long exp = get(ps, Tag.RSA_PUBLIC_EXPONENT);
                        if (size == null || size < 512 || size > 8192) throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_KEY_SIZE, "keystore: RSA size " + size);
                        if (exp == null) throw err(KeymasterDefs.KM_ERROR_INVALID_ARGUMENT, "keystore: RSA exponent missing");
                        g.initialize(new RSAKeyGenParameterSpec(size.intValue(), BigInteger.valueOf(exp)), RNG);
                    } else {
                        Long c = get(ps, Tag.EC_CURVE);
                        if (c == null) { if (size == null) throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_KEY_SIZE, "keystore: EC size"); c = curveForSize(size); extra.add(param(Tag.EC_CURVE, KeyParameterValue.ecCurve(c.intValue()))); }
                        if (size == null) extra.add(param(Tag.KEY_SIZE, KeyParameterValue.integer((int) sizeForCurve(c))));
                        g.initialize(new ECGenParameterSpec(curve(c)), RNG);
                    }
                    KeyPair kp = g.generateKeyPair();
                    e.material = kp.getPrivate().getEncoded();
                    e.cert = certificate(ps, kp.getPublic(), kp.getPrivate(), alg);
                } else throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_ALGORITHM, "keystore: algorithm " + alg);
            } catch (GeneralSecurityException x) { throw err(KeymasterDefs.KM_ERROR_UNKNOWN_ERROR, "keystore: " + x); }
            for (KeyParameter p : ps) extra.add(p);
            e.auths = characteristics(extra.toArray(new KeyParameter[0]), KeyOrigin.GENERATED);
            synchronized (Keystore.this) { e.id = newId(); store(e); }
            D.log("keystore: uid " + e.uid + " generated " + algName(alg) + " key, " + e.auths.length + " characteristics");
            return metadata(e);
        }
        public KeyMetadata importKey(KeyDescriptor k, KeyDescriptor attestKey, KeyParameter[] ps, int flags, byte[] data) {
            Broker.who("keystore2.importKey");
            String alias = ownAlias(k);
            if (attestKey != null || has(ps, Tag.ATTESTATION_CHALLENGE))
                throw err(KeymasterDefs.KM_ERROR_ATTESTATION_KEYS_NOT_PROVISIONED, "keystore: no attestation keys (software KeyMint)");
            Long alg = get(ps, Tag.ALGORITHM);
            if (alg == null || data == null) throw err(KeymasterDefs.KM_ERROR_INVALID_ARGUMENT, "keystore: algorithm/key missing");
            List<KeyParameter> extra = new ArrayList<>();
            Entry e = new Entry(); e.uid = Binder.getCallingUid(); e.alias = alias;
            try {
                if (alg == Algorithm.AES || alg == Algorithm.HMAC) {
                    long bits = data.length * 8L; Long size = get(ps, Tag.KEY_SIZE);
                    if (size != null && size != bits) throw err(KeymasterDefs.KM_ERROR_IMPORT_PARAMETER_MISMATCH, "keystore: key size");
                    if (alg == Algorithm.AES && bits != 128 && bits != 192 && bits != 256) throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_KEY_SIZE, "keystore: AES size " + bits);
                    if (size == null) extra.add(param(Tag.KEY_SIZE, KeyParameterValue.integer((int) bits)));
                    e.material = data.clone();
                } else if (alg == Algorithm.RSA) {
                    RSAPrivateCrtKey pk = (RSAPrivateCrtKey) KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(data));
                    PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(pk.getModulus(), pk.getPublicExponent()));
                    if (!has(ps, Tag.KEY_SIZE)) extra.add(param(Tag.KEY_SIZE, KeyParameterValue.integer(pk.getModulus().bitLength())));
                    if (!has(ps, Tag.RSA_PUBLIC_EXPONENT)) extra.add(param(Tag.RSA_PUBLIC_EXPONENT, KeyParameterValue.longInteger(pk.getPublicExponent().longValue())));
                    e.material = pk.getEncoded(); e.cert = certificate(ps, pub, pk, alg);
                } else if (alg == Algorithm.EC) {
                    PrivateKey pk = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(data));
                    java.security.interfaces.ECPrivateKey ek = (java.security.interfaces.ECPrivateKey) pk;
                    int bits = ek.getParams().getCurve().getField().getFieldSize();
                    long c = curveForSize(bits);
                    if (!has(ps, Tag.EC_CURVE)) extra.add(param(Tag.EC_CURVE, KeyParameterValue.ecCurve((int) c)));
                    if (!has(ps, Tag.KEY_SIZE)) extra.add(param(Tag.KEY_SIZE, KeyParameterValue.integer(bits)));
                    e.material = pk.getEncoded(); e.cert = certificate(ps, ecPublic(ek, curve(c)), pk, alg);
                } else throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_ALGORITHM, "keystore: algorithm " + alg);
            } catch (GeneralSecurityException | ClassCastException x) { throw err(KeymasterDefs.KM_ERROR_INVALID_ARGUMENT, "keystore: key data: " + x); }
            for (KeyParameter p : ps) extra.add(p);
            e.auths = characteristics(extra.toArray(new KeyParameter[0]), KeyOrigin.IMPORTED);
            synchronized (Keystore.this) { e.id = newId(); store(e); }
            D.log("keystore: uid " + e.uid + " imported " + algName(alg) + " key");
            return metadata(e);
        }
        public KeyMetadata importWrappedKey(KeyDescriptor k, KeyDescriptor wrapping, byte[] mask, KeyParameter[] ps,
                android.system.keystore2.AuthenticatorSpec[] auth) {
            throw err(KeymasterDefs.KM_ERROR_UNIMPLEMENTED, "keystore: wrapped key import not built");
        }
        public EphemeralStorageKeyResponse convertStorageKeyToEphemeral(KeyDescriptor k) {
            throw err(ResponseCode.PERMISSION_DENIED, "keystore: storage keys need the convert_storage_key permission");
        }
        public void deleteKey(KeyDescriptor k) { throw err(ResponseCode.PERMISSION_DENIED, "keystore: Domain.BLOB keys need the delete permission"); }

        public CreateOperationResponse createOperation(KeyDescriptor k, KeyParameter[] ps, boolean forced) {
            Broker.who("keystore2.createOperation");
            if (forced) throw err(ResponseCode.PERMISSION_DENIED, "keystore: forced operations need the req_forced_op permission");
            Entry e = find(k);
            if (e.material == null) throw err(ResponseCode.KEY_NOT_FOUND, "keystore: certificate entry");
            KeyParameter[] a = e.auths;
            Long purpose = get(ps, Tag.PURPOSE), alg = get(a, Tag.ALGORITHM);
            if (purpose == null || !has(a, Tag.PURPOSE, purpose)) throw err(KeymasterDefs.KM_ERROR_INCOMPATIBLE_PURPOSE, "keystore: purpose " + purpose);
            if (has(a, Tag.USER_SECURE_ID)) throw err(KeymasterDefs.KM_ERROR_KEY_USER_NOT_AUTHENTICATED, "keystore: no user authentication here (no lock screen)");
            long now = System.currentTimeMillis();
            Long active = get(a, Tag.ACTIVE_DATETIME), origExp = get(a, Tag.ORIGINATION_EXPIRE_DATETIME), useExp = get(a, Tag.USAGE_EXPIRE_DATETIME);
            if (active != null && now < active) throw err(KeymasterDefs.KM_ERROR_KEY_NOT_YET_VALID, "keystore: key not yet valid");
            boolean originate = purpose == KeyPurpose.ENCRYPT || purpose == KeyPurpose.SIGN;
            if ((originate && origExp != null && now > origExp) || (!originate && useExp != null && now > useExp))
                throw err(KeymasterDefs.KM_ERROR_KEY_EXPIRED, "keystore: key expired");
            Op op; List<KeyParameter> out = new ArrayList<>();
            try {
                if (alg == Algorithm.AES) op = aes(e, a, ps, purpose.intValue(), out);
                else if (alg == Algorithm.HMAC) op = hmac(e, a, ps, purpose.intValue());
                else if (alg == Algorithm.RSA || alg == Algorithm.EC) op = asym(e, a, ps, purpose.intValue(), alg);
                else throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_ALGORITHM, "keystore: algorithm " + alg);
            } catch (GeneralSecurityException x) { throw err(KeymasterDefs.KM_ERROR_UNKNOWN_ERROR, "keystore: " + x); }
            op.uid = e.uid;
            CreateOperationResponse r = new CreateOperationResponse();
            r.iOperation = op;
            if (!out.isEmpty()) { r.parameters = new KeyParameters(); r.parameters.keyParameter = out.toArray(new KeyParameter[0]); }
            return r;
        }
    }

    static String algName(long alg) { return alg == Algorithm.AES ? "AES" : alg == Algorithm.HMAC ? "HMAC" : alg == Algorithm.RSA ? "RSA" : alg == Algorithm.EC ? "EC" : String.valueOf(alg); }

    /** One value of a repeatable tag the operation asks for, which the key must allow (KeyMint: INCOMPATIBLE_*). */
    static long pick(KeyParameter[] key, KeyParameter[] ps, int tag, Long dflt, int error) {
        Long v = get(ps, tag);
        if (v == null) { if (dflt == null) throw err(error, "keystore: tag " + tag + " missing"); v = dflt; }
        if (!has(key, tag, v)) throw err(error, "keystore: tag " + tag + " value " + v + " not authorized");
        return v;
    }

    Op aes(Entry e, KeyParameter[] a, KeyParameter[] ps, int purpose, List<KeyParameter> out) throws GeneralSecurityException {
        if (purpose != KeyPurpose.ENCRYPT && purpose != KeyPurpose.DECRYPT) throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_PURPOSE, "keystore: AES purpose");
        long mode = pick(a, ps, Tag.BLOCK_MODE, null, KeymasterDefs.KM_ERROR_INCOMPATIBLE_BLOCK_MODE);
        long pad = pick(a, ps, Tag.PADDING, (long) PaddingMode.NONE, KeymasterDefs.KM_ERROR_INCOMPATIBLE_PADDING_MODE);
        if (pad == PaddingMode.PKCS7 && mode != BlockMode.ECB && mode != BlockMode.CBC) throw err(KeymasterDefs.KM_ERROR_INCOMPATIBLE_PADDING_MODE, "keystore: PKCS7 with mode " + mode);
        boolean enc = purpose == KeyPurpose.ENCRYPT;
        byte[] iv = bytes(ps, Tag.NONCE);
        if (iv != null && enc && !has(a, Tag.CALLER_NONCE)) throw err(KeymasterDefs.KM_ERROR_CALLER_NONCE_PROHIBITED, "keystore: caller nonce");
        String m = mode == BlockMode.ECB ? "ECB" : mode == BlockMode.CBC ? "CBC" : mode == BlockMode.CTR ? "CTR" : "GCM";
        Cipher c = Cipher.getInstance("AES/" + m + "/" + (pad == PaddingMode.PKCS7 ? "PKCS5Padding" : "NoPadding"));
        SecretKeySpec key = new SecretKeySpec(e.material, "AES");
        int om = enc ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE;
        if (mode == BlockMode.ECB) c.init(om, key);
        else {
            int n = mode == BlockMode.GCM ? 12 : 16;
            if (iv == null) {
                if (!enc) throw err(KeymasterDefs.KM_ERROR_MISSING_NONCE, "keystore: nonce missing");
                iv = new byte[n]; RNG.nextBytes(iv); out.add(param(Tag.NONCE, KeyParameterValue.blob(iv)));
            } else if (mode != BlockMode.GCM ? iv.length != 16 : iv.length != 12) throw err(KeymasterDefs.KM_ERROR_INVALID_NONCE, "keystore: nonce length");
            if (mode == BlockMode.GCM) {
                Long mac = get(ps, Tag.MAC_LENGTH), min = get(a, Tag.MIN_MAC_LENGTH);
                if (mac == null) throw err(KeymasterDefs.KM_ERROR_MISSING_MAC_LENGTH, "keystore: MAC length missing");
                if (mac % 8 != 0 || mac > 128 || mac < 96) throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_MAC_LENGTH, "keystore: MAC length " + mac);
                if (min != null && mac < min) throw err(KeymasterDefs.KM_ERROR_INVALID_MAC_LENGTH, "keystore: MAC length below minimum");
                c.init(om, key, new GCMParameterSpec(mac.intValue(), iv));
            } else c.init(om, key, new IvParameterSpec(iv));
        }
        return new CipherOp(c);
    }

    Op hmac(Entry e, KeyParameter[] a, KeyParameter[] ps, int purpose) throws GeneralSecurityException {
        if (purpose != KeyPurpose.SIGN && purpose != KeyPurpose.VERIFY) throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_PURPOSE, "keystore: HMAC purpose");
        long d = pick(a, ps, Tag.DIGEST, get(a, Tag.DIGEST), KeymasterDefs.KM_ERROR_INCOMPATIBLE_DIGEST);
        Long mac = get(ps, Tag.MAC_LENGTH), min = get(a, Tag.MIN_MAC_LENGTH);
        Mac h = Mac.getInstance("Hmac" + jcaDigest(d));
        h.init(new SecretKeySpec(e.material, "Hmac" + jcaDigest(d)));
        int full = h.getMacLength() * 8;
        if (purpose == KeyPurpose.SIGN) {
            if (mac == null) throw err(KeymasterDefs.KM_ERROR_MISSING_MAC_LENGTH, "keystore: MAC length missing");
            if (mac % 8 != 0 || mac > full) throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_MAC_LENGTH, "keystore: MAC length " + mac);
            if (min != null && mac < min) throw err(KeymasterDefs.KM_ERROR_INVALID_MAC_LENGTH, "keystore: MAC length below minimum");
        }
        return new MacOp(h, purpose == KeyPurpose.SIGN, mac == null ? full / 8 : mac.intValue() / 8, min == null ? 0 : min.intValue() / 8);
    }

    Op asym(Entry e, KeyParameter[] a, KeyParameter[] ps, int purpose, long alg) throws GeneralSecurityException {
        boolean rsa = alg == Algorithm.RSA;
        PrivateKey priv = KeyFactory.getInstance(rsa ? "RSA" : "EC").generatePrivate(new PKCS8EncodedKeySpec(e.material));
        PublicKey pub = CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(e.cert)).getPublicKey();
        if (purpose == KeyPurpose.SIGN || purpose == KeyPurpose.VERIFY) {
            long d = pick(a, ps, Tag.DIGEST, (long) Digest.NONE, KeymasterDefs.KM_ERROR_INCOMPATIBLE_DIGEST);
            String name;
            if (rsa) {
                long pad = pick(a, ps, Tag.PADDING, (long) PaddingMode.NONE, KeymasterDefs.KM_ERROR_INCOMPATIBLE_PADDING_MODE);
                if (pad == PaddingMode.NONE) {   // raw RSA: digest NONE only
                    if (d != Digest.NONE) throw err(KeymasterDefs.KM_ERROR_INCOMPATIBLE_DIGEST, "keystore: raw RSA with digest");
                    Cipher c = Cipher.getInstance("RSA/ECB/NoPadding");
                    if (purpose == KeyPurpose.SIGN) { c.init(Cipher.DECRYPT_MODE, priv); return new CipherOp(c).rawRsa(((java.security.interfaces.RSAKey) priv).getModulus()); }
                    c.init(Cipher.ENCRYPT_MODE, pub); return new CipherOp(c).rawRsaVerify(((java.security.interfaces.RSAKey) pub).getModulus());
                }
                if (pad == PaddingMode.RSA_PSS) { if (d == Digest.NONE) throw err(KeymasterDefs.KM_ERROR_INCOMPATIBLE_DIGEST, "keystore: PSS needs a digest"); name = jcaDigest(d) + "withRSA/PSS"; }
                else if (pad == PaddingMode.RSA_PKCS1_1_5_SIGN) name = jcaDigest(d) + "withRSA";
                else throw err(KeymasterDefs.KM_ERROR_INCOMPATIBLE_PADDING_MODE, "keystore: RSA signing padding " + pad);
            } else name = jcaDigest(d) + "withECDSA";
            Signature s = Signature.getInstance(name);
            if (purpose == KeyPurpose.SIGN) s.initSign(priv); else s.initVerify(pub);
            return new SignOp(s, purpose == KeyPurpose.SIGN);
        }
        if (rsa && (purpose == KeyPurpose.DECRYPT || purpose == KeyPurpose.ENCRYPT)) {
            long pad = pick(a, ps, Tag.PADDING, (long) PaddingMode.NONE, KeymasterDefs.KM_ERROR_INCOMPATIBLE_PADDING_MODE);
            Cipher c; java.security.Key key = purpose == KeyPurpose.DECRYPT ? priv : pub;
            int om = purpose == KeyPurpose.DECRYPT ? Cipher.DECRYPT_MODE : Cipher.ENCRYPT_MODE;
            if (pad == PaddingMode.RSA_OAEP) {
                long d = pick(a, ps, Tag.DIGEST, null, KeymasterDefs.KM_ERROR_INCOMPATIBLE_DIGEST);
                long mgf = get(ps, Tag.RSA_OAEP_MGF_DIGEST) != null ? pick(a, ps, Tag.RSA_OAEP_MGF_DIGEST, null, KeymasterDefs.KM_ERROR_INCOMPATIBLE_MGF_DIGEST) : Digest.SHA1;
                c = Cipher.getInstance("RSA/ECB/OAEPPadding");
                c.init(om, key, new OAEPParameterSpec(md(d), "MGF1", new MGF1ParameterSpec(md(mgf)), PSource.PSpecified.DEFAULT));
            } else if (pad == PaddingMode.RSA_PKCS1_1_5_ENCRYPT) { c = Cipher.getInstance("RSA/ECB/PKCS1Padding"); c.init(om, key); }
            else if (pad == PaddingMode.NONE) { c = Cipher.getInstance("RSA/ECB/NoPadding"); c.init(om, key); }
            else throw err(KeymasterDefs.KM_ERROR_INCOMPATIBLE_PADDING_MODE, "keystore: RSA encryption padding " + pad);
            return new CipherOp(c);
        }
        if (!rsa && purpose == KeyPurpose.AGREE_KEY) {
            KeyAgreement ka = KeyAgreement.getInstance("ECDH"); ka.init(priv);
            return new AgreeOp(ka);
        }
        throw err(KeymasterDefs.KM_ERROR_UNSUPPORTED_PURPOSE, "keystore: purpose " + purpose + " for " + algName(alg));
    }

    // ---- IKeystoreOperation ----
    abstract static class Op extends IKeystoreOperation.Stub {
        int uid; boolean done;
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        @Override public int getInterfaceVersion() { return IKeystoreOperation.VERSION; }
        @Override public String getInterfaceHash() { return IKeystoreOperation.HASH; }
        void check() {
            if (Binder.getCallingUid() != uid) throw err(ResponseCode.PERMISSION_DENIED, "keystore: not the operation's owner");
            if (done) throw err(KeymasterDefs.KM_ERROR_INVALID_OPERATION_HANDLE, "keystore: operation finished");
        }
        public synchronized void updateAad(byte[] aad) { check(); throw err(KeymasterDefs.KM_ERROR_INVALID_TAG, "keystore: no AAD for this operation"); }
        public synchronized byte[] update(byte[] in) {
            check();
            try { return in == null ? null : doUpdate(in); } catch (GeneralSecurityException x) { done = true; throw err(KeymasterDefs.KM_ERROR_UNKNOWN_ERROR, "keystore: " + x); }
        }
        public synchronized byte[] finish(byte[] in, byte[] sig) {
            check(); done = true;
            try { return doFinish(in == null ? new byte[0] : in, sig); }
            catch (AEADBadTagException x) { throw err(KeymasterDefs.KM_ERROR_VERIFICATION_FAILED, "keystore: tag mismatch"); }
            catch (GeneralSecurityException x) { throw err(KeymasterDefs.KM_ERROR_INVALID_ARGUMENT, "keystore: " + x); }
        }
        public synchronized void abort() { check(); done = true; }
        abstract byte[] doUpdate(byte[] in) throws GeneralSecurityException;
        abstract byte[] doFinish(byte[] in, byte[] sig) throws GeneralSecurityException;
    }
    static final class CipherOp extends Op {
        final Cipher c; BigInteger rawN; boolean rawVerify; final ByteArrayOutputStream raw = new ByteArrayOutputStream();
        CipherOp(Cipher c) { this.c = c; }
        CipherOp rawRsa(BigInteger n) { rawN = n; return this; }
        CipherOp rawRsaVerify(BigInteger n) { rawN = n; rawVerify = true; return this; }
        @Override public synchronized void updateAad(byte[] aad) {
            check();
            try { c.updateAAD(aad); } catch (IllegalStateException | UnsupportedOperationException x) { throw err(KeymasterDefs.KM_ERROR_INVALID_TAG, "keystore: " + x); }
        }
        byte[] doUpdate(byte[] in) { if (rawN != null) { raw.write(in, 0, in.length); return new byte[0]; } byte[] o = c.update(in); return o == null ? new byte[0] : o; }
        byte[] doFinish(byte[] in, byte[] sig) throws GeneralSecurityException {
            if (rawN == null) return c.doFinal(in);
            // KeyMint raw RSA: the input is left-padded with zeros to the modulus size and must be smaller than it
            raw.write(in, 0, in.length);
            int k = (rawN.bitLength() + 7) / 8; byte[] m = raw.toByteArray();
            if (m.length > k || new BigInteger(1, m).compareTo(rawN) >= 0) throw err(KeymasterDefs.KM_ERROR_INVALID_ARGUMENT, "keystore: input too long");
            byte[] p = new byte[k]; System.arraycopy(m, 0, p, k - m.length, m.length);
            if (!rawVerify) return c.doFinal(p);
            byte[] r = c.doFinal(sig == null ? new byte[0] : sig);   // public operation on the signature
            if (!MessageDigest.isEqual(r, p)) throw err(KeymasterDefs.KM_ERROR_VERIFICATION_FAILED, "keystore: signature mismatch");
            return null;
        }
    }
    static final class MacOp extends Op {
        final Mac m; final boolean sign; final int len, min;
        MacOp(Mac m, boolean sign, int len, int min) { this.m = m; this.sign = sign; this.len = len; this.min = min; }
        byte[] doUpdate(byte[] in) { m.update(in); return new byte[0]; }
        byte[] doFinish(byte[] in, byte[] sig) {
            m.update(in); byte[] full = m.doFinal();
            if (sign) return java.util.Arrays.copyOf(full, len);
            if (sig == null || sig.length < min || sig.length > full.length) throw err(KeymasterDefs.KM_ERROR_INVALID_MAC_LENGTH, "keystore: MAC length");
            if (!MessageDigest.isEqual(java.util.Arrays.copyOf(full, sig.length), sig)) throw err(KeymasterDefs.KM_ERROR_VERIFICATION_FAILED, "keystore: MAC mismatch");
            return null;
        }
    }
    static final class SignOp extends Op {
        final Signature s; final boolean sign;
        SignOp(Signature s, boolean sign) { this.s = s; this.sign = sign; }
        byte[] doUpdate(byte[] in) throws GeneralSecurityException { s.update(in); return new byte[0]; }
        byte[] doFinish(byte[] in, byte[] sig) throws GeneralSecurityException {
            s.update(in);
            if (sign) return s.sign();
            if (sig == null || !s.verify(sig)) throw err(KeymasterDefs.KM_ERROR_VERIFICATION_FAILED, "keystore: signature mismatch");
            return null;
        }
    }
    static final class AgreeOp extends Op {
        final KeyAgreement ka;
        AgreeOp(KeyAgreement ka) { this.ka = ka; }
        byte[] doUpdate(byte[] in) { throw err(KeymasterDefs.KM_ERROR_INVALID_ARGUMENT, "keystore: key agreement takes the peer key in finish"); }
        byte[] doFinish(byte[] in, byte[] sig) throws GeneralSecurityException {
            ka.doPhase(KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(in)), true);
            return ka.generateSecret();
        }
    }

    // ---- certificates (KeyMint without attestation) ----
    static PublicKey ecPublic(java.security.interfaces.ECPrivateKey k, String curve) throws GeneralSecurityException {
        com.android.internal.org.bouncycastle.asn1.x9.X9ECParameters x =
                com.android.internal.org.bouncycastle.asn1.sec.SECNamedCurves.getByName(curve);
        com.android.internal.org.bouncycastle.math.ec.ECPoint q = x.getG().multiply(k.getS()).normalize();
        return KeyFactory.getInstance("EC").generatePublic(new java.security.spec.ECPublicKeySpec(
                new java.security.spec.ECPoint(q.getAffineXCoord().toBigInteger(), q.getAffineYCoord().toBigInteger()), k.getParams()));
    }

    /** Self-signed when the key may sign (as KeyMint), otherwise unsigned (empty signature, as KeyMint for keys without
     *  SIGN purpose). Subject, serial and validity from CERTIFICATE_* (KeyMint defaults when absent). */
    static byte[] certificate(KeyParameter[] ps, PublicKey pub, PrivateKey priv, long alg) throws GeneralSecurityException {
        try {
            byte[] subj = bytes(ps, Tag.CERTIFICATE_SUBJECT), serial = bytes(ps, Tag.CERTIFICATE_SERIAL);
            Long nb = get(ps, Tag.CERTIFICATE_NOT_BEFORE), na = get(ps, Tag.CERTIFICATE_NOT_AFTER);
            com.android.internal.org.bouncycastle.asn1.x500.X500Name name = subj != null && subj.length > 0
                    ? com.android.internal.org.bouncycastle.asn1.x500.X500Name.getInstance(subj)
                    : new com.android.internal.org.bouncycastle.asn1.x500.X500Name("CN=Android Keystore Key");
            com.android.internal.org.bouncycastle.cert.X509v3CertificateBuilder b = new com.android.internal.org.bouncycastle.cert.X509v3CertificateBuilder(
                    name, serial != null ? new BigInteger(1, serial) : BigInteger.ONE, new Date(nb != null ? nb : 0L),
                    new Date(na != null ? na : 253402300799000L), name,
                    com.android.internal.org.bouncycastle.asn1.x509.SubjectPublicKeyInfo.getInstance(pub.getEncoded()));
            String sigAlg = alg == Algorithm.RSA ? "SHA256withRSA" : "SHA256withECDSA";
            com.android.internal.org.bouncycastle.operator.ContentSigner signer;
            if (has(ps, Tag.PURPOSE, KeyPurpose.SIGN)) signer = new com.android.internal.org.bouncycastle.operator.jcajce.JcaContentSignerBuilder(sigAlg).build(priv);
            else {
                final com.android.internal.org.bouncycastle.asn1.x509.AlgorithmIdentifier id =
                        new com.android.internal.org.bouncycastle.operator.DefaultSignatureAlgorithmIdentifierFinder().find(sigAlg);
                signer = new com.android.internal.org.bouncycastle.operator.ContentSigner() {
                    public com.android.internal.org.bouncycastle.asn1.x509.AlgorithmIdentifier getAlgorithmIdentifier() { return id; }
                    public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                    public byte[] getSignature() { return new byte[0]; }
                };
            }
            return b.build(signer).getEncoded();
        } catch (IOException | com.android.internal.org.bouncycastle.operator.OperatorCreationException | IllegalArgumentException x) {
            throw new GeneralSecurityException("certificate: " + x, x);
        }
    }
}
