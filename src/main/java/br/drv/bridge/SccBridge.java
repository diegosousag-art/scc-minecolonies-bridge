package br.drv.bridge;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.minecolonies.api.colony.IColony;
import com.minecolonies.api.colony.IColonyManager;
import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;
import com.minecolonies.api.colony.requestsystem.manager.IRequestManager;
import com.minecolonies.api.colony.requestsystem.request.IRequest;
import com.minecolonies.api.colony.requestsystem.requestable.IDeliverable;
import com.minecolonies.api.colony.requestsystem.requestable.Stack;
import com.minecolonies.api.colony.requestsystem.token.IToken;
import com.minecolonies.api.util.InventoryUtils;
import com.mojang.brigadier.context.CommandContext;
import de.scc.calculator.api.SccNetwork;
import de.scc.calculator.calc.StackKey;
import de.scc.calculator.network.NetworkView;
import de.scc.calculator.network.RequesterBlockEntity;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Ponte SCC <-> MineColonies.
 * Fase 1 (itens): pedidos que o armazem nao atendeu sao supridos com itens da rede SCC ligada ao armazem por um Barramento de Cabos.
 * Fase 2 (craft): o que faltar e craftavel entra numa linha de um Requester da mesma rede (o proprio SCC fabrica; precisa de um jogador online, como todo Requester);
 *   a linha e limpa quando o pedido some. Linhas que o jogador configurou a mao nunca sao tocadas.
 * Comando: /sccbridge status
 */
@Mod("sccbridge")
public class SccBridge {
    static final Logger LOG = LoggerFactory.getLogger("sccbridge");
    static final int INTERVALO_TICKS = 100;      // a cada 5 s
    static final int MAX_POR_PASSADA = 40;
    static final long MAX_CRAFT = 1024;          // teto de itens pedidos de uma vez ao Requester
    static final Gson GSON = new Gson();

    /** linha de Requester usada pela ponte, para limpar depois */
    static final class Linha { long x, y, z; int linha; String item; String dim; }

    private final Map<String, Long> tentativas = new HashMap<>();
    private final Map<String, Linha> usadas = new HashMap<>();   // id do pedido -> linha
    private MinecraftServer servidor;
    private int contador;
    private boolean avisouSemRequester;

    public SccBridge() {
        NeoForge.EVENT_BUS.register(this);
        LOG.info("SCC<->MineColonies bridge carregada (itens + craft via Requester)");
    }

    // ------------------------------------------------------------------ estado
    private Path arq() { return servidor.getWorldPath(LevelResource.ROOT).resolve("sccbridge-state.json"); }

    @SubscribeEvent public void iniciou(ServerStartedEvent e) {
        servidor = e.getServer();
        try { Path p = arq(); if (Files.exists(p)) { Map<String, Linha> m = GSON.fromJson(Files.readString(p), new TypeToken<Map<String, Linha>>() {}.getType()); if (m != null) usadas.putAll(m); } }
        catch (Throwable t) { LOG.warn("nao li o estado: {}", t.toString()); }
        LOG.info("estado carregado: {} linha(s) de Requester em uso pela ponte", usadas.size());
    }
    @SubscribeEvent public void parando(ServerStoppingEvent e) { salvar(); }
    private void salvar() { try { Files.writeString(arq(), GSON.toJson(usadas)); } catch (Throwable t) { LOG.warn("nao gravei o estado: {}", t.toString()); } }

    // ------------------------------------------------------------------ comando de diagnostico
    @SubscribeEvent public void comandos(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("sccbridge").requires(s -> s.hasPermission(2))
            .then(Commands.literal("status").executes(this::status)));
    }

    private int status(CommandContext<CommandSourceStack> c) {
        List<String> out = new ArrayList<>();
        try {
            List<IColony> cols = IColonyManager.getInstance().getAllColonies();
            out.add("colonias: " + cols.size() + " | linhas de Requester em uso pela ponte: " + usadas.size());
            for (IColony col : cols) {
                List<IWareHouse> ws = col.getServerBuildingManager().getWareHouses();
                IRequestManager rm = col.getRequestManager();
                int abertos = rm == null ? -1 : rm.getPlayerResolver().getAllAssignedRequests().size() + rm.getRetryingRequestResolver().getAllAssignedRequests().size();
                StringBuilder sb = new StringBuilder("- " + col.getName() + ": " + ws.size() + " armazem(ns), pedidos pendentes (jogador+tentativas): " + abertos);
                for (IWareHouse w : ws) {
                    NetworkView v = redeDoArmazem(col.getWorld(), w);
                    sb.append(" | armazem ").append(w.getPosition().toShortString()).append(": estantes=").append(w.getContainers().size())
                      .append(", rede SCC=").append(v == null ? "NAO ENCONTRADA" : "ligada (" + v.contents().size() + " tipos; " + requesters(v, col.getWorld()).size() + " Requester(s))");
                    sb.append(" | blocos SCC num raio de 12: ").append(blocosScc(col.getWorld(), w.getPosition()));
                }
                out.add(sb.toString());
            }
        } catch (Throwable t) { out.add("erro no diagnostico: " + t); }
        for (String l : out) { LOG.info("[status] {}", l); c.getSource().sendSuccess(() -> Component.literal(l), false); }
        return 1;
    }

    // ------------------------------------------------------------------ laco principal
    @SubscribeEvent public void tick(ServerTickEvent.Post e) {
        if (++contador < INTERVALO_TICKS) return;
        contador = 0;
        try {
            long agora = e.getServer().overworld().getGameTime();
            for (IColony colonia : IColonyManager.getInstance().getAllColonies()) {
                try { passada(colonia, agora); }
                catch (Throwable t) { LOG.warn("falha na colonia {}: {}", colonia.getName(), t.toString()); }
            }
        } catch (Throwable t) { LOG.warn("falha geral: {}", t.toString()); }
    }

    private void passada(IColony colonia, long agora) {
        Level mundo = colonia.getWorld();
        if (mundo == null || mundo.isClientSide) return;
        IRequestManager rm = colonia.getRequestManager();
        if (rm == null) return;
        List<IWareHouse> armazens = colonia.getServerBuildingManager().getWareHouses();
        if (armazens.isEmpty()) return;
        IWareHouse alvo = null; NetworkView rede = null;
        for (IWareHouse w : armazens) { NetworkView v = redeDoArmazem(mundo, w); if (v != null) { alvo = w; rede = v; break; } }
        if (rede == null) return;

        Set<String> abertosAgora = new HashSet<>();
        int tratados = 0;
        List<IToken<?>> filas = new ArrayList<>(rm.getPlayerResolver().getAllAssignedRequests());
        filas.addAll(rm.getRetryingRequestResolver().getAllAssignedRequests());
        for (IToken<?> token : filas) {
            String id = String.valueOf(token.getIdentifier());
            abertosAgora.add(id);
            if (tratados >= MAX_POR_PASSADA) continue;
            Long ultima = tentativas.get(id);
            if (ultima != null && agora - ultima < 600) continue;   // 30 s entre tentativas do mesmo pedido
            IRequest<?> req = rm.getRequestForToken(token);
            if (req == null || !(req.getRequest() instanceof IDeliverable d)) continue;
            tentativas.put(id, agora); tratados++;
            int falta = suprir(rede, alvo, d);
            if (falta < d.getCount()) { try { rm.reassignRequest(token, List.of()); } catch (Throwable t) { LOG.debug("reassign: {}", t.toString()); } }
            if (falta > 0 && d instanceof Stack s) pedirCraft(mundo, rede, id, s.getStack(), falta);
        }
        // pedidos que ja nao estao na fila: libera a linha do Requester
        for (Iterator<Map.Entry<String, Linha>> it = usadas.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Linha> en = it.next();
            if (abertosAgora.contains(en.getKey())) continue;
            liberar(mundo, en.getValue()); it.remove(); salvar();
        }
        if (tentativas.size() > 5000) tentativas.clear();
    }

    // ------------------------------------------------------------------ rede / itens
    /** procura um conector SCC encostado no predio do armazem ou nas estantes dele */
    private NetworkView redeDoArmazem(Level mundo, IWareHouse w) {
        List<BlockPos> bases = new ArrayList<>(w.getContainers());
        bases.add(w.getPosition());                                   // o proprio predio do armazem (o barramento pode estar colado nele)
        for (BlockPos base : bases) {
            for (Direction dir : Direction.values()) {
                try {
                    NetworkView v = SccNetwork.at(mundo, base.relative(dir));
                    if (v != null && SccNetwork.connected(v)) return v;
                } catch (Throwable ignorar) { }
            }
        }
        return null;
    }

    /** tira da rede SCC o que o pedido precisa e guarda no armazem; devolve quanto AINDA falta */
    private int suprir(NetworkView rede, IWareHouse armazem, IDeliverable pedido) {
        int falta = pedido.getCount();
        if (falta <= 0) return 0;
        for (Map.Entry<StackKey, Long> e : new ArrayList<>(rede.contents().entrySet())) {
            if (falta <= 0) break;
            if (e.getValue() <= 0) continue;
            ItemStack modelo = e.getKey().stack(1);
            if (modelo.isEmpty() || !pedido.matches(modelo)) continue;
            int quer = (int) Math.min(Math.min(falta, e.getValue()), modelo.getMaxStackSize());
            ItemStack tirou = SccNetwork.extract(rede, modelo, quer, false);
            if (tirou.isEmpty()) continue;
            ItemStack sobra = InventoryUtils.addItemStackToProviderWithResult(armazem.getTileEntity(), tirou);
            int guardou = tirou.getCount() - sobra.getCount();
            if (!sobra.isEmpty()) SccNetwork.insert(rede, sobra, false);   // devolve o que nao coube
            if (guardou > 0) { falta -= guardou; LOG.info("entregue ao armazem: {}x {}", guardou, modelo.getHoverName().getString()); }
        }
        return falta;
    }

    // ------------------------------------------------------------------ craft via Requester
    private List<RequesterBlockEntity> requesters(NetworkView rede, Level mundo) {
        List<RequesterBlockEntity> r = new ArrayList<>();
        try {
            for (BlockPos p : rede.nodes()) {
                BlockEntity be = mundo.getBlockEntity(p);
                if (be instanceof RequesterBlockEntity rq) r.add(rq);
            }
        } catch (Throwable t) { LOG.debug("requesters: {}", t.toString()); }
        return r;
    }

    private void pedirCraft(Level mundo, NetworkView rede, String idPedido, ItemStack modelo, int falta) {
        if (modelo == null || modelo.isEmpty() || usadas.containsKey(idPedido)) return;
        List<RequesterBlockEntity> rqs = requesters(rede, mundo);
        if (rqs.isEmpty()) {
            if (!avisouSemRequester) { avisouSemRequester = true; LOG.info("faltam itens no armazem, mas nao ha Requester na rede SCC: coloque um Requester ligado a rede para a ponte poder mandar craftar"); }
            return;
        }
        StackKey chave = StackKey.of(modelo);
        for (RequesterBlockEntity rq : rqs) {
            for (int i = 0; i < RequesterBlockEntity.ROWS; i++) {
                RequesterBlockEntity.Row row = rq.row(i);
                if (row.item != null) continue;                       // linha do jogador ou ja usada: nao mexe
                try {
                    rq.setItem(i, chave);
                    rq.setAmount(i, Math.min(MAX_CRAFT, falta));
                    if (!row.enabled) rq.toggle(i);
                    Linha l = new Linha(); BlockPos p = rq.getBlockPos(); l.x = p.getX(); l.y = p.getY(); l.z = p.getZ(); l.linha = i; l.item = chave.encode(); l.dim = mundo.dimension().location().toString();
                    usadas.put(idPedido, l); salvar();
                    LOG.info("craft pedido ao Requester em {}: {}x {}", p.toShortString(), Math.min(MAX_CRAFT, falta), modelo.getHoverName().getString());
                    return;
                } catch (Throwable t) { LOG.warn("nao consegui usar a linha {} do Requester: {}", i, t.toString()); }
            }
        }
        LOG.info("todos os Requesters da rede estao com as 6 linhas ocupadas; liberei nada: libere uma linha para o craft automatico");
    }

    private void liberar(Level mundo, Linha l) {
        try {
            BlockEntity be = mundo.getBlockEntity(new BlockPos((int) l.x, (int) l.y, (int) l.z));
            if (be instanceof RequesterBlockEntity rq) {
                RequesterBlockEntity.Row row = rq.row(l.linha);
                // so limpa se ainda for o item que a ponte colocou (o jogador pode ter trocado)
                if (row.item != null && row.item.encode().equals(l.item)) { rq.clearRow(l.linha); LOG.info("linha {} do Requester liberada (pedido concluido)", l.linha); }
            }
        } catch (Throwable t) { LOG.debug("liberar: {}", t.toString()); }
    }

    /** diagnostico: blocos do SCC (block entities do mod) perto de um ponto, e o que a rede enxerga em cada um */
    private String blocosScc(Level mundo, BlockPos centro) {
        StringBuilder sb = new StringBuilder(); int n = 0, carregados = 0;
        for (int dx = -12; dx <= 12; dx++) for (int dy = -8; dy <= 8; dy++) for (int dz = -12; dz <= 12; dz++) {
            BlockPos p = centro.offset(dx, dy, dz);
            if (!mundo.hasChunkAt(p)) continue;
            carregados++;
            BlockEntity be = mundo.getBlockEntity(p);
            if (be == null || !be.getClass().getName().startsWith("de.scc")) continue;
            n++;
            if (n <= 8) {
                String viu = "?";
                try { NetworkView v = SccNetwork.at(mundo, p); viu = v == null ? "sem rede" : (SccNetwork.connected(v) ? "REDE OK" : "rede desconectada"); } catch (Throwable t) { viu = "erro " + t.getClass().getSimpleName(); }
                sb.append("[").append(be.getClass().getSimpleName()).append(" ").append(p.toShortString()).append(" -> ").append(viu).append("] ");
            }
        }
        return n + " bloco(s) " + sb + (carregados == 0 ? "(chunk NAO carregado)" : "");
    }}
