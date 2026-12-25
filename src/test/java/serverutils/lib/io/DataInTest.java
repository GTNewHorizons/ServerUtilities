package serverutils.lib.io;

import static org.junit.Assert.*;

import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagByte;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagIntArray;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;

import org.junit.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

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
}
