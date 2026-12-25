package serverutils.lib.io;

import static org.junit.Assert.*;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagByte;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagIntArray;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;

import org.junit.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;

public class DataInTest {

    private final ByteBuf buffer = Unpooled.buffer();
    private final DataOut out = new DataOut(buffer);
    private final DataIn in = new DataIn(buffer);

    private void assertKept(NBTTagCompound nbt) {
        buffer.clear();
        out.writeNBT(nbt);
        assertEquals(nbt, in.readNBT());
        assertFalse(buffer.isReadable());
    }

    private static NBTTagCompound listOf(int size, NBTBase element) {
        NBTTagList list = new NBTTagList();
        for (int i = 0; i < size; i++) list.appendTag(element);
        NBTTagCompound nbt = new NBTTagCompound();
        nbt.setTag("a", list);
        return nbt;
    }

    @Test
    public void nbtIsKept() {
        assertKept(new NBTTagCompound());
        assertKept(listOf(0, null));

        // The tags that count the most for their size
        for (int size : new int[] { 1, 10_000, 1_000_000 }) {
            assertKept(listOf(size, new NBTTagCompound()));
            assertKept(listOf(size, new NBTTagByte((byte) 1)));
            assertKept(listOf(size, new NBTTagString("")));
            assertKept(listOf(size, new NBTTagList()));
        }

        NBTTagCompound nbt = new NBTTagCompound();
        for (int i = 0; i < 10_000; i++) nbt.setByte(Integer.toString(i, 36), (byte) i);
        nbt.setByte("", (byte) 1);
        nbt.setTag("ints", new NBTTagIntArray(new int[100_000]));
        nbt.setByteArray("bytes", new byte[100_000]);
        nbt.setString("text", "\u00e9\u4e2d\0");
        assertKept(nbt);
    }

    @Test
    public void missingNbtIsNull() {
        out.writeNBT(null);
        assertNull(in.readNBT());
    }

    @Test
    public void listCannotExceedThePacket() {
        buffer.writeByte(10).writeShort(0);
        buffer.writeByte(9).writeShort(1).writeByte('a');
        buffer.writeByte(0).writeInt(1_000_000);
        buffer.writeByte(0);
        assertThrows(RuntimeException.class, in::readNBT);
    }

    @Test
    public void stringsAreKept() {
        for (String s : new String[] { "", "a", "\u00e9\u4e2d", String.join("", Collections.nCopies(40_000, "ab")) }) {
            out.writeString(s);
            assertEquals(s, in.readString());
        }
        assertFalse(buffer.isReadable());
    }

    @Test
    public void collectionsAreKept() {
        for (int size : new int[] { 0, 1, 2, 1000 }) {
            // Empty strings take a single byte each
            List<String> list = Collections.nCopies(size, "");
            out.writeCollection(list, DataOut.STRING);
            assertEquals(list, in.readCollection(DataIn.STRING));
        }
        Collection<String> set = new HashSet<>(Arrays.asList("a", "b", "c"));
        out.writeCollection(set, DataOut.STRING);
        assertEquals(set, in.readCollection(DataIn.STRING));
        assertFalse(buffer.isReadable());
    }

    @Test
    public void mapsAreKept() {
        Map<String, String> linked = new LinkedHashMap<>();
        Map<Integer, String> ints = new LinkedHashMap<>();
        for (int i = 0; i < 1000; i++) {
            linked.put(Integer.toString(i), "");
            ints.put(i, "");
        }
        out.writeMap(linked, DataOut.STRING, DataOut.STRING);
        Map<String, String> read = in.readMap(DataIn.STRING, DataIn.STRING);
        assertEquals(linked, read);
        assertArrayEquals(linked.keySet().toArray(), read.keySet().toArray());

        out.writeMap(new HashMap<>(ints), DataOut.INT, DataOut.STRING);
        assertEquals(ints, in.readMap(DataIn.INT, DataIn.STRING));
        assertFalse(buffer.isReadable());
    }

    @Test
    public void sizesCannotExceedThePacket() {
        for (int size : new int[] { 9, 1_000_000, -1_000_000, Integer.MIN_VALUE }) {
            assertRejected(size, in::readString);
            assertRejected(size, () -> in.readCollection(DataIn.STRING));
            assertRejected(size, () -> in.readMap(DataIn.STRING, DataIn.STRING));
            assertRejected(size, () -> in.readMap(DataIn.INT, DataIn.STRING));
        }
    }

    private void assertRejected(int size, Runnable read) {
        buffer.clear();
        out.writeVarInt(size);
        out.writeLong(0);
        assertThrows(DecoderException.class, read::run);
    }
}
