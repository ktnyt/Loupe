package jp.nano.rawgallery;

import android.os.Build;
import android.os.Process;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/** Build information with a closed set of platform ABI names. */
record DiagnosticBuild(int versionCode, int sdk, int abiCode) {
  private static final List<String> ABIS =
      List.of("armeabi", "armeabi-v7a", "arm64-v8a", "x86", "x86_64", "riscv64");

  static DiagnosticBuild current(int versionCode) {
    String[] supported =
        Process.is64Bit() ? Build.SUPPORTED_64_BIT_ABIS : Build.SUPPORTED_32_BIT_ABIS;
    return new DiagnosticBuild(
        versionCode,
        Build.VERSION.SDK_INT,
        supported.length == 0 ? 0 : ABIS.indexOf(supported[0]) + 1);
  }

  void writeTo(JSONObject output) throws JSONException {
    output.put("version_code", versionCode).put("sdk_int", sdk);
    if (abiCode > 0 && abiCode <= ABIS.size()) output.put("preferred_abi", ABIS.get(abiCode - 1));
  }

  static boolean validSdk(int sdk) {
    return sdk >= Build.VERSION_CODES.R && sdk <= 10_000;
  }

  static boolean validAbi(Object value) {
    return value instanceof String abi && ABIS.contains(abi);
  }

  static boolean validAbiCode(int abiCode) {
    return abiCode >= 0 && abiCode <= ABIS.size();
  }
}
