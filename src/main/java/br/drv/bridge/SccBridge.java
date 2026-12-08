package br.drv.bridge;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.minecolonies.api.colony.IColony;
import com.minecolonies.api.colony.IColonyManager;
import com.minecolonies.api.colony.ICitizenData;
import com.minecolonies.api.colony.buildings.IBuilding;
import com.minecolonies.api.colony.requestsystem.requestable.MinimumStack;
import com.minecolonies.core.colony.buildings.workerbuildings.BuildingCook;
import com.mojang.brigadier.arguments.BoolArgumentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeHolder;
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
 * Comandos: /sccbridge status | config | restaurant <bool> | unimportant <bool> | all <bool>
 */
@Mod("sccbridge")
public class SccBridge {
    static final Logger LOG = LoggerFactory.getLogger("sccbridge");
    static final int INTERVALO_TICKS = 100;      // a cada 5 s
    static final int MAX_POR_PASSADA = 40;
    static final long MAX_CRAFT = 1024;          // teto de itens pedidos de uma vez ao Requester
    static final Gson GSON = new Gson();

    /** linha de Requester usada pela ponte, para limpar depois */
    static final class Linha { long x, y, z; int linha; String item; String dim; boolean categoria; long desde; int falhasBase; long visto; }
    /** tempo que uma linha do Requester continua ligada depois que o pedido some da fila (o MineColonies recria os pedidos com ids novos) */
    static final long GRACA_MS = 180_000L;

    private final Map<String, Long> tentativas = new HashMap<>();
    private final Map<String, Set<String>> descartados = new HashMap<>();   // pedido de categoria -> itens que o SCC reprovou (sem caminho de fabricacao)
    private final Map<String, Linha> usadas = new HashMap<>();   // id do pedido -> linha
    private MinecraftServer servidor;
    private int contador;
    private boolean avisouSemRequester;
    /** configuracao persistida: restaurante DESLIGADO por padrao; pedidos nao importantes ligados (comportamento antigo) */
    static final class Config { boolean restaurante = false; boolean naoImportantes = true; }
    private Config cfg = new Config();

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
        try { Path pc = arqCfg(); if (Files.exists(pc)) { Config c = GSON.fromJson(Files.readString(pc), Config.class); if (c != null) cfg = c; } }
        catch (Throwable t) { LOG.warn("nao li a config: {}", t.toString()); }
        LOG.info("estado carregado: {} linha(s) de Requester em uso pela ponte | refeitorio={} naoImportantes={}", usadas.size(), cfg.restaurante, cfg.naoImportantes);
    }
    private Path arqCfg() { return servidor.getWorldPath(LevelResource.ROOT).resolve("sccbridge-config.json"); }
    private void salvarCfg() { try { Files.writeString(arqCfg(), GSON.toJson(cfg)); } catch (Throwable t) { LOG.warn("nao gravei a config: {}", t.toString()); } }
    @SubscribeEvent public void parando(ServerStoppingEvent e) { salvar(); }
    private void salvar() { try { Files.writeString(arq(), GSON.toJson(usadas)); } catch (Throwable t) { LOG.warn("nao gravei o estado: {}", t.toString()); } }

    // ------------------------------------------------------------------ comando de diagnostico
    @SubscribeEvent public void comandos(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("sccbridge").requires(s -> s.hasPermission(2))
            .then(Commands.literal("status").executes(this::status))
            .then(Commands.literal("config").executes(c -> { respostaCfg(c); return 1; }))
            .then(Commands.literal("restaurant").then(Commands.argument("enabled", BoolArgumentType.bool()).executes(c -> { cfg.restaurante = BoolArgumentType.getBool(c, "enabled"); salvarCfg(); respostaCfg(c); return 1; })))
            .then(Commands.literal("unimportant").then(Commands.argument("enabled", BoolArgumentType.bool()).executes(c -> { cfg.naoImportantes = BoolArgumentType.getBool(c, "enabled"); salvarCfg(); respostaCfg(c); return 1; })))
            .then(Commands.literal("all").then(Commands.argument("enabled", BoolArgumentType.bool()).executes(c -> { boolean b = BoolArgumentType.getBool(c, "enabled"); cfg.naoImportantes = b; cfg.restaurante = b; salvarCfg(); respostaCfg(c); return 1; }))));
    }

    private void respostaCfg(CommandContext<CommandSourceStack> c) {
        String m = "SCC Bridge: restaurant requests = " + (cfg.restaurante ? "ENABLED" : "disabled") + " | unimportant requests = " + (cfg.naoImportantes ? "enabled" : "DISABLED")
            + "  (/sccbridge restaurant <true|false>, /sccbridge unimportant <true|false>, /sccbridge all <true|false>)";
        c.getSource().sendSuccess(() -> Component.literal(m), false);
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

        validarLinhas(mundo);
        Set<String> abertosAgora = new HashSet<>();
        Set<Object> asyncIds = new HashSet<>();
        if (!cfg.naoImportantes) {
            try { for (ICitizenData cd : colonia.getCitizenManager().getCitizens()) { if (cd.getJob() != null) asyncIds.addAll(cd.getJob().getAsyncRequests()); } }
            catch (Throwable t) { LOG.debug("async: {}", t.toString()); }
        }
        int tratados = 0;
        List<IToken<?>> filas = new ArrayList<>(rm.getPlayerResolver().getAllAssignedRequests());
        filas.addAll(rm.getRetryingRequestResolver().getAllAssignedRequests());
        for (IToken<?> token : filas) {
            String id = String.valueOf(token.getIdentifier());
            abertosAgora.add(id);
            Linha uso = usadas.get(id); if (uso != null) uso.visto = System.currentTimeMillis();
            if (tratados >= MAX_POR_PASSADA) continue;
            Long ultima = tentativas.get(id);
            if (ultima != null && agora - ultima < 600) continue;   // 30 s entre tentativas do mesmo pedido
            IRequest<?> req = rm.getRequestForToken(token);
            if (req == null || !(req.getRequest() instanceof IDeliverable d)) continue;
            if (!cfg.restaurante && veioDoRefeitorio(colonia, rm, req)) continue;
            if (!cfg.naoImportantes && !importante(rm, req, asyncIds)) continue;
            tentativas.put(id, agora); tratados++;
            int falta = suprir(rede, alvo, d);
            if (falta < d.getCount()) { try { rm.reassignRequest(token, List.of()); } catch (Throwable t) { LOG.debug("reassign: {}", t.toString()); } }
            if (falta > 0 && !usadas.containsKey(id)) {
                if (d instanceof Stack s) pedirCraft(mundo, rede, id, s.getStack(), falta, false);
                else {
                    ItemStack alvoCraft = escolherParaCraft(mundo, rede, d, descartados.getOrDefault(id, Set.of()));
                    if (alvoCraft != null) pedirCraft(mundo, rede, id, alvoCraft, falta, true);
                    else descartados.remove(id);   // todos reprovados: recomeca do melhor no proximo ciclo
                }
            }
        }
        // pedidos que ja nao estao na fila: libera a linha do Requester
        for (Iterator<Map.Entry<String, Linha>> it = usadas.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Linha> en = it.next();
            if (abertosAgora.contains(en.getKey())) continue;
            Linha lv = en.getValue();
            if (System.currentTimeMillis() - (lv.visto > 0 ? lv.visto : lv.desde) < GRACA_MS) continue;   // pode ser so o pedido recriado com id novo
            liberar(mundo, en.getValue()); it.remove(); salvar();
        }
        if (tentativas.size() > 5000) tentativas.clear();
    }


    /** confere as linhas do Requester usadas pela ponte: (1) esvaziada/trocada por fora -> refaz o pedido; (2) pedido de categoria que o SCC reprovou -> descarta o item e tenta o proximo melhor */
    private void validarLinhas(Level mundo) {
        boolean mudou = false;
        for (Iterator<Map.Entry<String, Linha>> it = usadas.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Linha> en = it.next(); Linha l = en.getValue();
            try {
                BlockPos bp = new BlockPos((int) l.x, (int) l.y, (int) l.z);
                if (!mundo.hasChunkAt(bp)) continue;
                BlockEntity be = mundo.getBlockEntity(bp);
                boolean ok = false; RequesterBlockEntity rq = null; RequesterBlockEntity.Row row = null;
                if (be instanceof RequesterBlockEntity r) { rq = r; row = r.row(l.linha); ok = row.item != null && row.item.encode().equals(l.item); }
                if (!ok) { it.remove(); tentativas.remove(en.getKey()); mudou = true; LOG.info("linha {} do Requester em {} {} {} nao tem mais o item da ponte; o pedido sera refeito", l.linha, l.x, l.y, l.z); continue; }
                // veredito do proprio SCC: falhas novas desde que a ponte colocou o item (sem caminho de fabricacao / falta material)
                if (l.categoria && row.fails > l.falhasBase && System.currentTimeMillis() - l.desde > 8000) {
                    LOG.info("SCC reprovou {} (state={}, lastFail={}, gap={}, fails={}); tentando o proximo melhor", l.item, row.state, row.lastFail, row.gap, row.fails);
                    descartados.computeIfAbsent(en.getKey(), k -> new HashSet<>()).add(idDoItem(row.item));
                    rq.clearRow(l.linha);
                    it.remove(); tentativas.remove(en.getKey()); mudou = true;
                }
            } catch (Throwable t) { LOG.debug("validar: {}", t.toString()); }
        }
        if (mudou) salvar();
    }

    private static String idDoItem(StackKey k) {
        try { return BuiltInRegistries.ITEM.getKey(k.stack(1).getItem()).toString(); } catch (Throwable t) { return String.valueOf(k); }
    }
    // ------------------------------------------------------------------ filtros de origem
    /** o pedido (ou o pedido-raiz dele) veio do Refeitorio (predio do cozinheiro)? */
    private boolean veioDoRefeitorio(IColony col, IRequestManager rm, IRequest<?> req) {
        try {
            IRequest<?> r = req;
            for (int i = 0; i < 20 && r != null; i++) {
                if (ehRefeitorio(col, rm, r)) return true;
                r = r.hasParent() ? rm.getRequestForToken(r.getParent()) : null;
            }
        } catch (Throwable t) { LOG.debug("refeitorio: {}", t.toString()); }
        return false;
    }
    private boolean ehRefeitorio(IColony col, IRequestManager rm, IRequest<?> r) {
        try {
            var quem = r.getRequester();
            if (quem == null) return false;
            IBuilding b = col.getServerBuildingManager().getBuilding(quem.getLocation().getInDimensionLocation());
            if (b instanceof BuildingCook) return true;
            String nome = quem.getRequesterDisplayName(rm, r).getString().toLowerCase(Locale.ROOT);
            return nome.startsWith("refeit") || nome.startsWith("restaurant") || nome.startsWith("cook");
        } catch (Throwable t) { return false; }
    }

    /** mesmo criterio do filtro "Apenas mostrar solicitacoes importantes" do MineColonies: fora estoque minimo (MinimumStack) e pedidos assincronos de trabalhadores */
    private boolean importante(IRequestManager rm, IRequest<?> req, Set<Object> asyncIds) {
        try {
            IRequest<?> raiz = req;
            for (int i = 0; i < 20 && raiz.hasParent(); i++) { IRequest<?> pai = rm.getRequestForToken(raiz.getParent()); if (pai == null) break; raiz = pai; }
            if (raiz.getRequest() instanceof MinimumStack) return false;
            return !asyncIds.contains(raiz.getId());
        } catch (Throwable t) { return true; }
    }

    // ------------------------------------------------------------------ qualidade / escolha de craft
    /** nota de qualidade: durabilidade + atributos (armadura, dano...) do item */
    static double qualidade(ItemStack s) {
        double q = s.getMaxDamage();
        try { for (var m : s.getAttributeModifiers().modifiers()) q += 100.0 * m.modifier().amount(); } catch (Throwable ignorar) { }
        return q;
    }

    /** nada no estoque: ordem de tentativa = melhor item que parece fabricavel (receitas do jogo base) -> depois os outros do mais simples/barato (menor qualidade) ao mais complexo; pula os que o SCC ja reprovou */
    private ItemStack escolherParaCraft(Level mundo, NetworkView rede, IDeliverable pedido, Set<String> excluidos) {
        try {
            List<ItemStack> cands = new ArrayList<>();
            for (Item it : BuiltInRegistries.ITEM) {
                ItemStack s = new ItemStack(it);
                if (s.isEmpty() || !pedido.matches(s)) continue;
                if (excluidos.contains(BuiltInRegistries.ITEM.getKey(it).toString())) continue;
                cands.add(s);
            }
            if (cands.isEmpty()) return null;
            cands.sort(Comparator.comparingDouble(SccBridge::qualidade).reversed());
            Map<Item, List<RecipeHolder<?>>> receitas = indiceReceitas(mundo);
            Map<StackKey, Long> estoque = rede.contents();
            for (ItemStack c : cands) if (fabricavel(mundo, receitas, estoque, c.getItem(), 10, new HashMap<>(), new HashSet<>())) return c;
            ItemStack barato = null; int custo = Integer.MAX_VALUE;
            for (ItemStack c : cands) {
                int k = custoReceita(mundo, receitas, c.getItem());
                if (k < custo || (k == custo && barato != null && qualidade(c) < qualidade(barato))) { custo = k; barato = c; }
            }
            return barato != null ? barato : cands.get(cands.size() - 1);
        } catch (Throwable t) { LOG.warn("escolha de craft falhou: {}", t.toString()); return null; }
    }
    /** todas as receitas do jogo (bancada, fornalha, etc.) indexadas pelo item que produzem */
    private static Map<Item, List<RecipeHolder<?>>> indiceReceitas(Level mundo) {
        Map<Item, List<RecipeHolder<?>>> idx = new HashMap<>();
        for (RecipeHolder<?> h : mundo.getRecipeManager().getRecipes()) {
            try {
                var tipo = BuiltInRegistries.RECIPE_TYPE.getKey(h.value().getType());
                if (tipo == null || !"minecraft".equals(tipo.getNamespace())) continue;   // so bancada/fornalha do jogo base: o SCC nao monta caminho por maquinas de outros mods
                ItemStack r = h.value().getResultItem(mundo.registryAccess());
                if (!r.isEmpty()) idx.computeIfAbsent(r.getItem(), k -> new ArrayList<>()).add(h);
            } catch (Throwable ignorar) { }
        }
        return idx;
    }

    private static List<RecipeHolder<?>> receitasDe(Level mundo, Map<Item, List<RecipeHolder<?>>> todas, Item item) {
        return todas.getOrDefault(item, List.of());
    }
    private int custoReceita(Level mundo, Map<Item, List<RecipeHolder<?>>> todas, Item item) {
        int melhor = Integer.MAX_VALUE;
        for (RecipeHolder<?> h : receitasDe(mundo, todas, item)) {
            int n = 0; for (Ingredient i : h.value().getIngredients()) if (!i.isEmpty()) n++;
            melhor = Math.min(melhor, n);
        }
        return melhor;
    }

    /** tem os ingredientes na rede (ou da para fabricar o ingrediente que falta, ate a profundidade dada)? */
    private boolean fabricavel(Level mundo, Map<Item, List<RecipeHolder<?>>> todas, Map<StackKey, Long> estoque, Item item, int prof, Map<Item, Boolean> memo, Set<Item> emAnalise) {
        if (prof <= 0) return false;
        Boolean pronto = memo.get(item);
        if (pronto != null) return pronto;
        if (!emAnalise.add(item)) return false;   // ciclo de receitas
        boolean r = fabricavel1(mundo, todas, estoque, item, prof, memo, emAnalise);
        emAnalise.remove(item);
        memo.put(item, r);
        return r;
    }

    private boolean fabricavel1(Level mundo, Map<Item, List<RecipeHolder<?>>> todas, Map<StackKey, Long> estoque, Item item, int prof, Map<Item, Boolean> memo, Set<Item> emAnalise) {
        for (RecipeHolder<?> h : receitasDe(mundo, todas, item)) {
            Map<StackKey, Long> restante = new HashMap<>(estoque);
            boolean ok = true;
            for (Ingredient ing : h.value().getIngredients()) {
                if (ing.isEmpty()) continue;
                boolean achou = false;
                for (Map.Entry<StackKey, Long> e : restante.entrySet()) {
                    if (e.getValue() > 0 && ing.test(e.getKey().stack(1))) { e.setValue(e.getValue() - 1); achou = true; break; }
                }
                if (!achou) {
                    for (ItemStack opcao : ing.getItems()) { if (fabricavel(mundo, todas, estoque, opcao.getItem(), prof - 1, memo, emAnalise)) { achou = true; break; } }
                }
                if (!achou) { ok = false; break; }
            }
            if (ok) return true;
        }
        return false;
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
        List<Map.Entry<StackKey, Long>> ordem = new ArrayList<>(rede.contents().entrySet());
        if (!(pedido instanceof Stack)) ordem.sort(Comparator.comparingDouble((Map.Entry<StackKey, Long> en) -> qualidade(en.getKey().stack(1))).reversed());   // categoria (ferramenta/armadura/arma): melhor primeiro
        for (Map.Entry<StackKey, Long> e : ordem) {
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

    private void pedirCraft(Level mundo, NetworkView rede, String idPedido, ItemStack modelo, int falta, boolean categoria) {
        if (modelo == null || modelo.isEmpty() || usadas.containsKey(idPedido)) return;
        List<RequesterBlockEntity> rqs = requesters(rede, mundo);
        if (rqs.isEmpty()) {
            if (!avisouSemRequester) { avisouSemRequester = true; LOG.info("faltam itens no armazem, mas nao ha Requester na rede SCC: coloque um Requester ligado a rede para a ponte poder mandar craftar"); }
            return;
        }
        StackKey chave = StackKey.of(modelo);
        // ja existe uma linha da ponte pedindo esse mesmo item (o pedido foi recriado com outro id): so mantem ela ligada
        for (Linha ex : usadas.values()) { if (chave.encode().equals(ex.item)) { ex.visto = System.currentTimeMillis(); return; } }
        for (RequesterBlockEntity rq : rqs) {
            for (int i = 0; i < RequesterBlockEntity.ROWS; i++) {
                RequesterBlockEntity.Row row = rq.row(i);
                if (row.item != null) continue;                       // linha do jogador ou ja usada: nao mexe
                try {
                    rq.setItem(i, chave);
                    rq.setAmount(i, Math.min(MAX_CRAFT, falta));
                    if (!row.enabled) rq.toggle(i);
                    Linha l = new Linha(); BlockPos p = rq.getBlockPos(); l.x = p.getX(); l.y = p.getY(); l.z = p.getZ(); l.linha = i; l.item = chave.encode(); l.dim = mundo.dimension().location().toString();
                    l.categoria = categoria; l.desde = System.currentTimeMillis(); l.falhasBase = row.fails;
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
