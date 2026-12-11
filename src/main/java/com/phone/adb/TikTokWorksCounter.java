package com.phone.adb;

import org.w3c.dom.*;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.*;
import java.util.concurrent.TimeUnit;

/** Exact profile-grid counting. An incomplete or ambiguous grid never becomes a total. */
final class TikTokWorksCounter {
    static final int EXACT_LIMIT=100;
    static final int LIMIT=EXACT_LIMIT+1;
    private TikTokWorksCounter() { }
    static Optional<TikTokProfileStats.Count> count(TikTokDevice device,String username,TikTokUi initial,
                                                   Predicate<Element> cover) throws Exception {
        int delay=Math.max(0,Integer.parseInt(AndroidCollector.setting("TIKTOK_WORKS_COUNT_SCROLL_WAIT_MS","700")));
        int seconds=Math.max(1,Integer.parseInt(AndroidCollector.setting("TIKTOK_WORKS_COUNT_TIMEOUT_SECONDS","60")));
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);
        Snapshot first=snapshot(initial,cover,device.height()),current=first;
        if(first.covers()==0)return Optional.empty();
        Set<Long> positions=new HashSet<>(first.positions());
        boolean indexed=first.indexed();int moved=0,stopped=0;
        if(indexed && positions.size()>=LIMIT)return Optional.of(new TikTokProfileStats.Count(LIMIT,"adb_grid_limit",true));
        try {
            for(int attempts=0;attempts<100 && System.nanoTime()<deadline;attempts++) {
                Boolean scrolled=device.scrollProfileGrid(true);
                if(scrolled==null)return Optional.empty();
                if(scrolled)moved++;
                if(delay>0)Thread.sleep(delay);
                TikTokUi ui=new TikTokUi(device.source());
                if(!ui.username().isBlank() && !username.equalsIgnoreCase(ui.username()))return Optional.empty();
                Snapshot after=snapshot(ui,cover,device.height());
                indexed &= after.indexed();positions.addAll(after.positions());
                if(indexed && positions.size()>=LIMIT)return Optional.of(new TikTokProfileStats.Count(LIMIT,"adb_grid_limit",true));
                stopped=!scrolled && !after.loading() && current.fingerprint().equals(after.fingerprint())?stopped+1:0;
                current=after;
                if(stopped>=2) {
                    if(indexed && !positions.isEmpty() && Collections.min(positions)==0
                            && Collections.max(positions)+1==positions.size())
                        return Optional.of(new TikTokProfileStats.Count(positions.size(),"adb_grid_positions"));
                    if(moved==0 && first.fits() && current.fits() && first.fingerprint().equals(current.fingerprint()))
                        return Optional.of(new TikTokProfileStats.Count(first.covers(),"adb_complete_single_page_grid"));
                    return Optional.empty();
                }
                // Without absolute row/column indexes, different pages cannot be safely de-duplicated.
                if(scrolled && !indexed)return Optional.empty();
            }
            return Optional.empty();
        } finally {
            if(moved>0) {
                boolean restored=false;
                for(int attempts=0;attempts<moved*2+5;attempts++) {
                    Boolean back=device.scrollProfileGrid(false);
                    if(Boolean.FALSE.equals(back)){restored=true;break;}
                    if(back==null)break;
                    if(delay>0)Thread.sleep(delay);
                }
                if(!restored)throw new IllegalStateException("作品数量统计后未确认返回作品网格顶部");
            }
        }
    }
    private record Snapshot(int covers,Set<Long> positions,boolean indexed,boolean fits,boolean loading,String fingerprint) { }
    private static Snapshot snapshot(TikTokUi ui,Predicate<Element> cover,int height) {
        Map<String,Element> cells=new TreeMap<>();
        for(Element node:ui.nodes())if(cover.test(node) && !node.getAttribute("bounds").isBlank())cells.put(node.getAttribute("bounds"),node);
        Set<Long> positions=new HashSet<>();boolean indexed=!cells.isEmpty(),fits=!cells.isEmpty();
        StringBuilder fingerprint=new StringBuilder();
        for(var cell:cells.entrySet()) {
            Element node=cell.getValue(),item=null,grid=null;
            for(Node parent=node;parent instanceof Element e;parent=parent.getParentNode()) {
                if(item==null && e.hasAttribute("item-row"))item=e;
                if(e.getAttribute("class").matches(".*(?:RecyclerView|GridView).*")){grid=e;break;}
            }
            long position=-1;
            try {
                int columns=Integer.parseInt(grid.getAttribute("collection-columns"));
                int row=Integer.parseInt(item.getAttribute("item-row")),column=Integer.parseInt(item.getAttribute("item-column"));
                if(columns>0 && columns<=10 && row>=0 && column>=0 && column<columns
                        && "1".equals(item.getAttribute("item-row-span")) && "1".equals(item.getAttribute("item-column-span")))position=(long)row*columns+column;
            }catch(RuntimeException ignored){ }
            if(position<0)indexed=false;else positions.add(position);
            Matcher bounds=Pattern.compile("\\[\\d+,(\\d+)]\\[\\d+,(\\d+)]").matcher(cell.getKey());
            fits &= bounds.matches() && Integer.parseInt(bounds.group(2))<height-40;
            fingerprint.append(cell.getKey()).append(':').append(position).append(':').append(TikTokUi.label(node)).append(';');
        }
        indexed &= positions.size()==cells.size();
        boolean loading=ui.nodes().stream().anyMatch(n->n.getAttribute("class").contains("ProgressBar") || Set.of("Loading","Loading...","加载中","加载中...").contains(TikTokUi.label(n)));
        return new Snapshot(cells.size(),positions,indexed,fits,loading,fingerprint.toString());
    }
}
