// Writes be/test/exec/test_data/iceberg_dv/deletion_vectors.puffin with the Iceberg library itself, so that the
// StarRocks BE reads a deletion vector blob serialized by Iceberg (see IcebergDeleteBuilderTest).
//
// Build and run (Iceberg 1.10.0; the class sits in the Iceberg package because BitmapPositionDeleteIndex is not public):
//   javac -cp "$CP" -d out GenerateDeletionVectors.java && java -cp "out:$CP" org.apache.iceberg.deletes.GenerateDeletionVectors OUT.puffin
// where CP holds iceberg-api, iceberg-core, iceberg-bundled-guava, RoaringBitmap, jackson-core/databind/annotations and slf4j-api.
package org.apache.iceberg.deletes;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.Map;
import org.apache.iceberg.Files;
import org.apache.iceberg.puffin.BlobMetadata;
import org.apache.iceberg.puffin.Blob;
import org.apache.iceberg.puffin.Puffin;
import org.apache.iceberg.puffin.PuffinWriter;
import org.apache.iceberg.puffin.StandardBlobTypes;

public class GenerateDeletionVectors {
    static final long KEY1 = 1L << 32;

    // First blob: a few positions, one at the 16-bit and one at the 32-bit container boundary.
    static BitmapPositionDeleteIndex small() {
        BitmapPositionDeleteIndex index = new BitmapPositionDeleteIndex();
        for (long p : new long[] {0, 1, 2, 7, 100, 65535, 65536, 1000000}) {
            index.delete(p);
        }
        return index;
    }

    // Second blob: an array container, a bitmap container (every 3rd row of 0..17997), a run (200000..200999) and
    // positions behind the first 32 bits.
    static BitmapPositionDeleteIndex large() {
        BitmapPositionDeleteIndex index = new BitmapPositionDeleteIndex();
        for (long i = 0; i < 6000; i++) {
            index.delete(i * 3);
        }
        index.delete(200000L, 201000L);
        index.delete(KEY1 + 5);
        index.delete(KEY1 + 6);
        index.delete(2 * KEY1 + 1);
        return index;
    }

    public static void main(String[] args) throws Exception {
        File out = new File(args[0]);
        out.delete();
        PuffinWriter writer = Puffin.write(Files.localOutput(out)).createdBy("starrocks-be-test").build();
        String[] names = {"small", "large"};
        BitmapPositionDeleteIndex[] indexes = {small(), large()};
        for (int i = 0; i < indexes.length; i++) {
            ByteBuffer bytes = indexes[i].serialize();
            BlobMetadata meta = writer.write(new Blob(
                    StandardBlobTypes.DV_V1,
                    java.util.Collections.emptyList(),
                    -1L,
                    -1L,
                    bytes,
                    null,
                    Map.of("referenced-data-file", "data-" + names[i] + ".parquet",
                            "cardinality", Long.toString(indexes[i].cardinality()))));
            System.out.println(names[i] + ": offset=" + meta.offset() + " length=" + meta.length()
                    + " cardinality=" + indexes[i].cardinality());
        }
        writer.finish();
        writer.close();
        System.out.println("file size=" + out.length());
    }
}
