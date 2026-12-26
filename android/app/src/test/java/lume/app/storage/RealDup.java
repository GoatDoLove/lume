package lume.app.storage;

import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowParcelFileDescriptor;
import org.robolectric.util.ReflectionHelpers;

/**
 * O do Robolectric não duplica de fato. Este abre o mesmo arquivo por /proc, com vida própria como no
 * Android. Em Java porque o Kotlin não deixa esconder um método estático herdado.
 */
@Implements(ParcelFileDescriptor.class)
public class RealDup extends ShadowParcelFileDescriptor {
    @Implementation
    protected static ParcelFileDescriptor dup(FileDescriptor original) throws IOException {
        int number = ReflectionHelpers.getField(original, "fd");
        File same = new File("/proc/self/fd/" + number).getCanonicalFile();
        return ParcelFileDescriptor.open(same, ParcelFileDescriptor.MODE_READ_WRITE);
    }
}
