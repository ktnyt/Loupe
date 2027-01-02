package jp.nano.rawgallery;

import android.app.AppComponentFactory;
import android.app.Service;
import android.content.Intent;

/** Installed only by isolated-move.gradle. The virtual card APK must never use a real cloud. */
public final class IsolatedTargetFactory extends AppComponentFactory {
  public static volatile E2Space.Remote remote;

  @Override
  public Service instantiateService(ClassLoader cl, String name, Intent intent)
      throws InstantiationException, IllegalAccessException, ClassNotFoundException {
    if (E2TargetJob.class.getName().equals(name))
      return new E2TargetJob((photos, bucket) -> java.util.Objects.requireNonNull(remote));
    return super.instantiateService(cl, name, intent);
  }
}
