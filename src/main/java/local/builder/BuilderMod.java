package local.builder;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.blocks.BlockStateArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

import java.util.*;

public class BuilderMod implements ModInitializer {

    static final int MAX_BLOCKS = 1_000_000;
    static final Map<UUID, Session> SESSIONS = new HashMap<>();

    static final class Session {
        BlockPos p1, p2;
        Map<BlockPos, BlockState> clip = new LinkedHashMap<>();
        Deque<Map<BlockPos, BlockState>> undo = new ArrayDeque<>();
    }

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((d, ctx, sel) -> register(d, ctx));
    }

    private void register(CommandDispatcher<CommandSourceStack> d, CommandBuildContext ctx) {
        d.register(Commands.literal("b")
            .then(Commands.literal("pos1").executes(c -> setPos(c, 1)))
            .then(Commands.literal("pos2").executes(c -> setPos(c, 2)))
            .then(Commands.literal("set")
                .then(Commands.argument("block", BlockStateArgument.block(ctx))
                    .executes(this::cmdSet)))
            .then(Commands.literal("replace")
                .then(Commands.argument("from", BlockStateArgument.block(ctx))
                    .then(Commands.argument("to", BlockStateArgument.block(ctx))
                        .executes(this::cmdReplace))))
            .then(Commands.literal("walls")
                .then(Commands.argument("block", BlockStateArgument.block(ctx))
                    .executes(this::cmdWalls)))
            .then(Commands.literal("sphere")
                .then(Commands.argument("block", BlockStateArgument.block(ctx))
                    .then(Commands.argument("radius", IntegerArgumentType.integer(1, 60))
                        .executes(this::cmdSphere))))
            .then(Commands.literal("copy").executes(this::cmdCopy))
            .then(Commands.literal("paste").executes(this::cmdPaste))
            .then(Commands.literal("rotate").executes(this::cmdRotate))
            .then(Commands.literal("undo").executes(this::cmdUndo))
            .then(Commands.literal("house")
                .executes(c -> cmdHouse(c, 9, 7, 4))
                .then(Commands.argument("width", IntegerArgumentType.integer(5, 40))
                    .then(Commands.argument("depth", IntegerArgumentType.integer(5, 40))
                        .then(Commands.argument("height", IntegerArgumentType.integer(3, 12))
                            .executes(c -> cmdHouse(c,
                                IntegerArgumentType.getInteger(c, "width"),
                                IntegerArgumentType.getInteger(c, "depth"),
                                IntegerArgumentType.getInteger(c, "height"))))))));
    }

    private static ServerPlayer player(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        return c.getSource().getPlayerOrException();
    }
    private static ServerLevel level(ServerPlayer p) { return (ServerLevel) p.level(); }
    private static Session session(ServerPlayer p) {
        return SESSIONS.computeIfAbsent(p.getUUID(), k -> new Session());
    }
    private static int ok(CommandContext<CommandSourceStack> c, String s) {
        c.getSource().sendSuccess(() -> Component.literal(s), false);
        return 1;
    }
    private static int err(CommandContext<CommandSourceStack> c, String s) {
        c.getSource().sendFailure(Component.literal(s));
        return 0;
    }
    private static void apply(ServerLevel lv, Session s, Map<BlockPos, BlockState> edits) {
        Map<BlockPos, BlockState> old = new LinkedHashMap<>();
        for (var e : edits.entrySet()) {
            BlockPos p = e.getKey();
            old.put(p, lv.getBlockState(p));
            lv.setBlock(p, e.getValue(), 2);
        }
        s.undo.push(old);
        while (s.undo.size() > 20) s.undo.removeLast();
    }
    private static int[] region(Session s) {
        if (s.p1 == null || s.p2 == null) return null;
        return new int[]{
            Math.min(s.p1.getX(), s.p2.getX()), Math.min(s.p1.getY(), s.p2.getY()), Math.min(s.p1.getZ(), s.p2.getZ()),
            Math.max(s.p1.getX(), s.p2.getX()), Math.max(s.p1.getY(), s.p2.getY()), Math.max(s.p1.getZ(), s.p2.getZ())};
    }
    private static long volume(int[] r) {
        return (long) (r[3] - r[0] + 1) * (r[4] - r[1] + 1) * (r[5] - r[2] + 1);
    }

    private int setPos(CommandContext<CommandSourceStack> c, int n) throws CommandSyntaxException {
        ServerPlayer p = player(c);
        Session s = session(p);
        BlockPos pos = p.blockPosition().below();
        if (n == 1) s.p1 = pos; else s.p2 = pos;
        return ok(c, "pos" + n + " = " + pos.getX() + " " + pos.getY() + " " + pos.getZ());
    }

    private int cmdSet(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        ServerPlayer p = player(c); Session s = session(p);
        int[] r = region(s);
        if (r == null) return err(c, "First set pos1 and pos2");
        if (volume(r) > MAX_BLOCKS) return err(c, "Region too big");
        BlockState st = BlockStateArgument.getBlock(c, "block").getState();
        Map<BlockPos, BlockState> m = new LinkedHashMap<>();
        for (int x = r[0]; x <= r[3]; x++) for (int y = r[1]; y <= r[4]; y++) for (int z = r[2]; z <= r[5]; z++)
            m.put(new BlockPos(x, y, z), st);
        apply(level(p), s, m);
        return ok(c, m.size() + " blocks changed");
    }

    private int cmdReplace(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        ServerPlayer p = player(c); Session s = session(p);
        int[] r = region(s);
        if (r == null) return err(c, "First set pos1 and pos2");
        if (volume(r) > MAX_BLOCKS) return err(c, "Region too big");
        Block from = BlockStateArgument.getBlock(c, "from").getState().getBlock();
        BlockState to = BlockStateArgument.getBlock(c, "to").getState();
        ServerLevel lv = level(p);
        Map<BlockPos, BlockState> m = new LinkedHashMap<>();
        for (int x = r[0]; x <= r[3]; x++) for (int y = r[1]; y <= r[4]; y++) for (int z = r[2]; z <= r[5]; z++) {
            BlockPos bp = new BlockPos(x, y, z);
            if (lv.getBlockState(bp).getBlock() == from) m.put(bp, to);
        }
        apply(lv, s, m);
        return ok(c, m.size() + " blocks replaced");
    }

    private int cmdWalls(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        ServerPlayer p = player(c); Session s = session(p);
        int[] r = region(s);
        if (r == null) return err(c, "First set pos1 and pos2");
        if (volume(r) > MAX_BLOCKS) return err(c, "Region too big");
        BlockState st = BlockStateArgument.getBlock(c, "block").getState();
        Map<BlockPos, BlockState> m = new LinkedHashMap<>();
        for (int x = r[0]; x <= r[3]; x++) for (int y = r[1]; y <= r[4]; y++) for (int z = r[2]; z <= r[5]; z++)
            if (x == r[0] || x == r[3] || z == r[2] || z == r[5]) m.put(new BlockPos(x, y, z), st);
        apply(level(p), s, m);
        return ok(c, m.size() + " blocks changed");
    }

    private int cmdSphere(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        ServerPlayer p = player(c); Session s = session(p);
        int rad = IntegerArgumentType.getInteger(c, "radius");
        BlockState st = BlockStateArgument.getBlock(c, "block").getState();
        BlockPos o = p.blockPosition();
        Map<BlockPos, BlockState> m = new LinkedHashMap<>();
        for (int x = -rad; x <= rad; x++) for (int y = -rad; y <= rad; y++) for (int z = -rad; z <= rad; z++)
            if (x * x + y * y + z * z <= rad * rad + rad) m.put(o.offset(x, y, z), st);
        apply(level(p), s, m);
        return ok(c, m.size() + " blocks changed");
    }

    private int cmdCopy(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        ServerPlayer p = player(c); Session s = session(p);
        int[] r = region(s);
        if (r == null) return err(c, "First set pos1 and pos2");
        if (volume(r) > MAX_BLOCKS) return err(c, "Region too big");
        ServerLevel lv = level(p);
        BlockPos o = p.blockPosition();
        s.clip = new LinkedHashMap<>();
        for (int x = r[0]; x <= r[3]; x++) for (int y = r[1]; y <= r[4]; y++) for (int z = r[2]; z <= r[5]; z++) {
            BlockPos bp = new BlockPos(x, y, z);
            s.clip.put(bp.subtract(o), lv.getBlockState(bp));
        }
        return ok(c, s.clip.size() + " blocks copied");
    }

    private int cmdPaste(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        ServerPlayer p = player(c); Session s = session(p);
        if (s.clip.isEmpty()) return err(c, "Clipboard is empty (use /b copy)");
        BlockPos o = p.blockPosition();
        Map<BlockPos, BlockState> m = new LinkedHashMap<>();
        for (var e : s.clip.entrySet()) m.put(o.offset(e.getKey()), e.getValue());
        apply(level(p), s, m);
        return ok(c, m.size() + " blocks pasted");
    }

    private int cmdRotate(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        Session s = session(player(c));
        if (s.clip.isEmpty()) return err(c, "Clipboard is empty");
        Map<BlockPos, BlockState> n = new LinkedHashMap<>();
        for (var e : s.clip.entrySet()) {
            BlockPos k = e.getKey();
            n.put(new BlockPos(-k.getZ(), k.getY(), k.getX()), e.getValue().rotate(Rotation.CLOCKWISE_90));
        }
        s.clip = n;
        return ok(c, "Clipboard rotated 90 degrees");
    }

    private int cmdUndo(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        ServerPlayer p = player(c); Session s = session(p);
        if (s.undo.isEmpty()) return err(c, "Nothing to undo");
        Map<BlockPos, BlockState> old = s.undo.pop();
        ServerLevel lv = level(p);
        for (var e : old.entrySet()) lv.setBlock(e.getKey(), e.getValue(), 2);
        return ok(c, old.size() + " blocks restored");
    }

    static final Block[] WALLS = {Blocks.OAK_PLANKS, Blocks.SPRUCE_PLANKS, Blocks.BIRCH_PLANKS,
        Blocks.STONE_BRICKS, Blocks.WHITE_TERRACOTTA, Blocks.SMOOTH_SANDSTONE};
    static final Block[] FRAMES = {Blocks.OAK_LOG, Blocks.DARK_OAK_LOG, Blocks.SPRUCE_LOG, Blocks.STRIPPED_OAK_LOG};
    static final Block[] FLOORS = {Blocks.COBBLESTONE, Blocks.STONE_BRICKS, Blocks.SPRUCE_PLANKS, Blocks.POLISHED_ANDESITE};
    static final Block[] ROOFS = {Blocks.DARK_OAK_PLANKS, Blocks.BRICKS, Blocks.SPRUCE_PLANKS,
        Blocks.DEEPSLATE_BRICKS, Blocks.RED_TERRACOTTA};

    private int cmdHouse(CommandContext<CommandSourceStack> c, int w, int d, int h) throws CommandSyntaxException {
        ServerPlayer p = player(c); Session s = session(p);
        ServerLevel lv = level(p);
        Random rnd = new Random();
        BlockState wall = WALLS[rnd.nextInt(WALLS.length)].defaultBlockState();
        BlockState frame = FRAMES[rnd.nextInt(FRAMES.length)].defaultBlockState();
        BlockState floor = FLOORS[rnd.nextInt(FLOORS.length)].defaultBlockState();
        BlockState roof = ROOFS[rnd.nextInt(ROOFS.length)].defaultBlockState();
        BlockState glass = Blocks.GLASS.defaultBlockState();
        BlockState air = Blocks.AIR.defaultBlockState();

        BlockPos o = p.blockPosition().offset(2, -1, 2);
        Map<BlockPos, BlockState> m = new LinkedHashMap<>();

        for (int x = 0; x < w; x++) for (int z = 0; z < d; z++) m.put(o.offset(x, 0, z), floor);
        for (int y = 1; y <= h; y++) for (int x = 0; x < w; x++) for (int z = 0; z < d; z++) {
            boolean edgeX = x == 0 || x == w - 1, edgeZ = z == 0 || z == d - 1;
            BlockState st;
            if (edgeX && edgeZ) st = frame;
            else if (edgeX || edgeZ) st = wall;
            else st = air;
            m.put(o.offset(x, y, z), st);
        }
        for (int x = 2; x < w - 2; x += 2) {
            if (x == w / 2) continue;
            m.put(o.offset(x, 2, 0), glass);
            m.put(o.offset(x, 2, d - 1), glass);
        }
        if (d >= 5) {
            m.put(o.offset(0, 2, d / 2), glass);
            m.put(o.offset(w - 1, 2, d / 2), glass);
        }
        m.put(o.offset(w / 2, 1, 0), air);
        m.put(o.offset(w / 2, 2, 0), air);
        for (int i = 0; i <= d - 1 - i; i++) {
            int y = h + 1 + i;
            for (int x = -1; x <= w; x++) {
                m.put(o.offset(x, y, i), roof);
                m.put(o.offset(x, y, d - 1 - i), roof);
            }
            for (int z = i + 1; z <= d - 2 - i; z++) {
                m.put(o.offset(0, y, z), wall);
                m.put(o.offset(w - 1, y, z), wall);
            }
        }
        apply(lv, s, m);
        return ok(c, "House built (" + w + "x" + d + "x" + h + "). Use /b undo to remove it.");
    }
  }
