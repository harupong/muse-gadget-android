# Android invokes this overload by reflection on the concrete trust manager.
-keep class jp.nuits.muse.protocol.MuseTrustManager {
    public java.util.List checkServerTrusted(java.security.cert.X509Certificate[], java.lang.String, java.lang.String);
}
