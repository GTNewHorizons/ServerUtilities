package serverutils.lib.config;

import static org.junit.Assert.*;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import serverutils.ServerUtilitiesRegistry;
import serverutils.lib.io.DataIn;
import serverutils.lib.io.DataOut;

public class ConfigListTest {

    private final ByteBuf buffer = Unpooled.buffer();
    private final DataOut out = new DataOut(buffer);
    private final Map<String, ConfigValueProvider> registered = new HashMap<>(
            ServerUtilitiesRegistry.CONFIG_VALUE_PROVIDERS);

    @Before
    public void registerProviders() {
        register(ConfigNull.ID, () -> ConfigNull.INSTANCE);
        register(ConfigList.ID, () -> new ConfigList<>(ConfigNull.INSTANCE));
        register(ConfigInt.ID, () -> new ConfigInt(0));
    }

    @After
    public void restoreProviders() {
        ServerUtilitiesRegistry.CONFIG_VALUE_PROVIDERS.clear();
        ServerUtilitiesRegistry.CONFIG_VALUE_PROVIDERS.putAll(registered);
    }

    private static void register(String id, Supplier<ConfigValue> provider) {
        ServerUtilitiesRegistry.CONFIG_VALUE_PROVIDERS.put(id, provider::get);
    }

    private ConfigList<ConfigValue> read() {
        ConfigList<ConfigValue> list = new ConfigList<>(ConfigNull.INSTANCE);
        list.readData(new DataIn(buffer));
        return list;
    }

    private void writeHeader(String type, int size) {
        out.writeString(type);
        if (type.equals(ConfigInt.ID)) new ConfigInt(0).writeData(out);
        out.writeBoolean(false);
        out.writeVarInt(size);
    }

    @Test
    public void listsKeepTheirValues() {
        ConfigList<ConfigInt> list = new ConfigList<>(new ConfigInt(3, 1, 9));
        list.list.add(new ConfigInt(4, 2, 8));
        list.list.add(new ConfigInt(5));
        list.setDistinct(true);
        list.writeData(out);
        byte[] written = new byte[buffer.readableBytes()];
        buffer.getBytes(0, written);

        ConfigList<ConfigValue> read = read();
        assertFalse(buffer.isReadable());
        assertEquals(2, read.list.size());
        assertEquals(4, ((ConfigInt) read.list.get(0)).getInt());
        assertEquals(2, ((ConfigInt) read.list.get(0)).getMin());
        assertEquals(8, ((ConfigInt) read.list.get(0)).getMax());

        buffer.clear();
        read.writeData(out);
        byte[] rewritten = new byte[buffer.readableBytes()];
        buffer.getBytes(0, rewritten);
        assertArrayEquals(written, rewritten);
    }

    @Test
    public void listsOfListsKeepTheirValues() {
        ConfigList<ConfigInt> inner = new ConfigList<>(new ConfigInt(0));
        inner.list.add(new ConfigInt(7));
        ConfigList<ConfigList<ConfigInt>> outer = new ConfigList<>(new ConfigList<>(new ConfigInt(0)));
        outer.list.add(inner);
        outer.writeData(out);

        ConfigList<?> read = (ConfigList<?>) read().list.get(0);
        assertEquals(7, ((ConfigInt) read.list.get(0)).getInt());
    }

    @Test
    public void emptyListsAreAccepted() {
        writeHeader(ConfigNull.ID, 0);
        assertTrue(read().list.isEmpty());
    }

    @Test
    public void sizeCannotExceedThePacket() {
        writeHeader(ConfigInt.ID, 1_000_000);
        new ConfigInt(1).writeData(out);
        assertThrows(DecoderException.class, this::read);
    }

    @Test
    public void nullValuesAreRejected() {
        writeHeader(ConfigNull.ID, 3);
        out.writeInt(0);
        assertThrows(DecoderException.class, this::read);
    }

    @Test
    public void elementsDoNotCopyTheTemplateValues() {
        int[] copies = { 0 };
        register("counted", () -> new ConfigInt(0) {

            @Override
            public ConfigInt copy() {
                copies[0]++;
                return super.copy();
            }
        });

        out.writeString(ConfigList.ID);
        out.writeString("counted");
        new ConfigInt(0).writeData(out);
        out.writeBoolean(false);
        out.writeVarInt(50);
        for (int i = 0; i < 50; i++) new ConfigInt(i).writeData(out);

        out.writeBoolean(false);
        out.writeVarInt(20);
        for (int i = 0; i < 20; i++) writeHeader(ConfigNull.ID, 0);

        assertEquals(20, read().list.size());
        assertEquals(0, copies[0]);
    }
}
