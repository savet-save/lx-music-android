# jaudiotagger also supports desktop Java. Android tag editing uses AndroidArtwork
# and accesses the encoded bytes via Artwork.getBinaryData().
-dontwarn java.awt.image.BufferedImage
-dontwarn javax.imageio.ImageIO
-dontwarn javax.imageio.stream.ImageInputStream

# ID3 frames are constructed by name for reading, writing and version conversion.
-keep,allowoptimization class org.jaudiotagger.tag.id3.framebody.FrameBody* {
    public <init>();
    public <init>(java.nio.ByteBuffer, int);
    public <init>(org.jaudiotagger.**);
}

# ID3Tags.copyObject looks up a copy constructor using the object's runtime type.
-keepclassmembers,allowoptimization class * extends org.jaudiotagger.tag.id3.AbstractTagItem {
    public <init>(org.jaudiotagger.**);
}
-keepclassmembers,allowoptimization class * extends org.jaudiotagger.tag.datatype.AbstractDataType {
    public <init>(org.jaudiotagger.**);
}

# ASF (WMA) registers its chunk readers from class literals.
-keep,allowoptimization,allowobfuscation class * implements org.jaudiotagger.audio.asf.io.ChunkReader {
    public <init>();
}
