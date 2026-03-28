package com.sodol.dscw.cli_util_apps;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;

/**
 * One-time setup utility: exports the localhost certificate from the add-in keystore
 * and imports it into the Windows Trusted Root CA store (requires UAC elevation).
 * Word/Office needs this to trust the HTTPS add-in server.
 */
public class ImportAddinCert {

    public static void main(String[] args) throws Exception {
        String wd = System.getProperty("user.dir");
        for (int i = 0; i < args.length - 1; i++) {
            if ("--wd".equals(args[i])) {
                wd = args[i + 1];
            }
        }

        Path keystorePath = Path.of(wd, "data", "addin_keystore.p12");
        Path certPath = Path.of(wd, "data_runtime", "addin_localhost.cer");

        // Export the certificate from the keystore
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var is = Files.newInputStream(keystorePath)) {
            ks.load(is, "headlessrider".toCharArray());
        }

        Certificate cert = ks.getCertificate("localhost");
        if (cert == null) {
            System.out.println("ERROR: No certificate found with alias 'localhost'");
            System.exit(1);
        }

        Files.write(certPath, cert.getEncoded());
        System.out.println("Exported certificate to: " + certPath);

        // Import into Windows Trusted Root CA store via elevated certutil
        System.out.println("Importing certificate into Windows Trusted Root CA store...");
        ProcessBuilder pb = new ProcessBuilder(
                "powershell", "-Command",
                "Start-Process", "certutil",
                "-ArgumentList", "'-addstore Root \"" + certPath + "\"'",
                "-Verb", "RunAs",
                "-Wait"
        );
        pb.inheritIO();
        Process proc = pb.start();
        int exitCode = proc.waitFor();

        if (exitCode == 0) {
            System.out.println("Certificate imported successfully.");
        } else {
            System.out.println("Import failed with exit code " + exitCode);
            System.exit(1);
        }
    }
}
