package com.ghost.ghostos.runtime;

import android.app.AlertDialog;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.View.OnClickListener;
import android.widget.Button;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.text.DateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** GNOME-inspired native browser backed only by RuntimePaths.rootfs. */
public final class FileManagerView extends LinearLayout {
    private final MainActivity activity;
    private final LinearLayout sidebar, content;
    private final GridLayout grid;
    private final ScrollView listing;
    private final EditText pathBar;
    private final TextView status;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ArrayDeque<String> back = new ArrayDeque<>(), forward = new ArrayDeque<>();
    private DebianFileRepository repo;
    private String path = "/";
    private boolean gridMode = true, disposed;

    public FileManagerView(MainActivity a) {
        super(a); activity = a; setOrientation(HORIZONTAL); setBackgroundColor(Color.rgb(30,32,38));
        sidebar = new LinearLayout(a); sidebar.setOrientation(VERTICAL); sidebar.setPadding(10,16,10,10); sidebar.setBackgroundColor(Color.rgb(22,24,29));
        addView(sidebar, new LinearLayout.LayoutParams(GhostTheme.dp(a,142), -1)); buildPlaces();
        content = new LinearLayout(a); content.setOrientation(VERTICAL); content.setPadding(10,10,10,10); addView(content, new LinearLayout.LayoutParams(0,-1,1));
        LinearLayout nav = new LinearLayout(a); nav.setGravity(Gravity.CENTER_VERTICAL);
        addButton(nav,"‹",GhostTheme.BORDER,v -> goBack()); addButton(nav,"›",GhostTheme.BORDER,v -> goForward()); addButton(nav,"↑",GhostTheme.BORDER,v -> goUp());
        pathBar = new EditText(a); pathBar.setSingleLine(true); pathBar.setTextColor(GhostTheme.TEXT_PRIMARY); pathBar.setHintTextColor(GhostTheme.TEXT_MUTED); pathBar.setHint("Debian path"); pathBar.setText("/");
        pathBar.setBackground(round(Color.rgb(19,26,34),GhostTheme.BORDER,24)); pathBar.setPadding(14,0,14,0); pathBar.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_GO); pathBar.setOnEditorActionListener((v, action, event) -> { String target=pathBar.getText().toString().trim(); if(target.length()==0) target="/"; open(target); return true; }); nav.addView(pathBar,new LinearLayout.LayoutParams(0,46,1));
        pathBar.setOnFocusChangeListener((v, hasFocus) -> { if(!hasFocus) pathBar.setText(path); });
        addButton(nav,"☰",GhostTheme.BORDER,v -> sidebar.setVisibility(sidebar.getVisibility()==VISIBLE?GONE:VISIBLE)); addButton(nav,"▦",GhostTheme.ACCENT_BLUE,v -> toggleGrid()); addButton(nav,"+ New",GhostTheme.ACCENT_GREEN,v -> newMenu());
        Button home=button("← Home",GhostTheme.BORDER); home.setOnClickListener(v->a.navigateHomeFromFileManager()); nav.addView(home);
        content.addView(nav); status=GhostTheme.monoLabel(a,"",11,GhostTheme.TEXT_MUTED); status.setPadding(4,8,4,8); content.addView(status);
        listing=new ScrollView(a); grid=new GridLayout(a); grid.setColumnCount(3); grid.setUseDefaultMargins(true); listing.addView(grid); content.addView(listing,new LinearLayout.LayoutParams(-1,0,1));
        try { repo=new DebianFileRepository(new DebianPathResolver(new RuntimePaths(a).rootfs)); load("/"); } catch(Exception e){status.setText("Debian rootfs unavailable: "+e.getMessage());}
    }
    private void buildPlaces(){ sidebar.addView(GhostTheme.monoLabel(activity,"PLACES",12,GhostTheme.TEXT_MUTED)); place("Home","/root"); place("OS Root","/"); place("Users","/home"); place("Config","/etc"); place("Programs","/usr"); place("Temp","/tmp"); }
    private void toggleGrid(){gridMode=!gridMode; grid.setColumnCount(gridMode?3:1); load(path);}
    private void place(String label,String target){Button b=button(label,GhostTheme.BORDER); b.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL); b.setOnClickListener(v->open(target)); sidebar.addView(b);}
    private Button button(String text,int color){Button b=GhostTheme.actionButton(activity,text,color); b.setTextSize(12); b.setMinHeight(42); return b;}
    private void addButton(LinearLayout row,String text,int color,OnClickListener l){Button b=button(text,color); b.setOnClickListener(l); row.addView(b);}
    private GradientDrawable round(int fill,int stroke,int radius){GradientDrawable d=new GradientDrawable();d.setColor(fill);d.setStroke(1,stroke);d.setCornerRadius(GhostTheme.dp(activity,radius));return d;}
    private void open(String p){if(!"/".equals(p)){back.push(path);forward.clear();}load(p);}
    private void goBack(){if(!back.isEmpty()){forward.push(path);load(back.pop());}}
    private void goForward(){if(!forward.isEmpty()){back.push(path);load(forward.pop());}}
    private void goUp(){if(!"/".equals(path)){int i=path.lastIndexOf('/');open(i<=0?"/":path.substring(0,i));}}
    private void load(String requested){if(repo==null||disposed)return; status.setText("Loading "+requested+"…"); io.execute(()->{try{List<DebianFileEntry> e=repo.list(requested);post(()->render(requested,e));}catch(Exception x){post(()->status.setText("Cannot open "+requested+": "+msg(x)));}});}
    private void render(String p,List<DebianFileEntry> entries){if(disposed)return;path=p;pathBar.setText(p);grid.removeAllViews();Collections.sort(entries,Comparator.comparing(DebianFileEntry::isDirectory).reversed().thenComparing(DebianFileEntry::getName,String.CASE_INSENSITIVE_ORDER));for(DebianFileEntry e:entries)if(!e.isHidden())addEntry(e);status.setText(entries.size()+" entries  •  real Debian rootfs");}
    private void addEntry(DebianFileEntry e){LinearLayout tile=new LinearLayout(activity);tile.setOrientation(VERTICAL);tile.setGravity(Gravity.CENTER);tile.setPadding(6,10,6,10);tile.setBackground(round(Color.rgb(30,32,38),GhostTheme.BORDER,8)); TextView icon=GhostTheme.monoLabel(activity,e.isDirectory()?"▰":e.isSymbolicLink()?"↗":"▤",30,e.isDirectory()?Color.rgb(98,160,234):GhostTheme.TEXT_PRIMARY);tile.addView(icon);TextView name=GhostTheme.monoLabel(activity,e.getName(),12,GhostTheme.TEXT_PRIMARY);name.setGravity(Gravity.CENTER);tile.addView(name);GridLayout.LayoutParams lp=new GridLayout.LayoutParams();lp.width=0;lp.columnSpec=GridLayout.spec(GridLayout.UNDEFINED,1f);lp.setMargins(4,4,4,4);tile.setLayoutParams(lp);tile.setOnClickListener(v->{if(e.isDirectory())open(e.getGuestPath());else if(e.isSymbolicLink())tryOpenLink(e);else inspect(e);});tile.setOnLongClickListener(v->{menu(e);return true;});grid.addView(tile);}
    private void tryOpenLink(DebianFileEntry e){io.execute(()->{try{repo.list(e.getGuestPath());post(()->open(e.getGuestPath()));}catch(Exception x){post(()->inspect(e));}});}
    private void inspect(DebianFileEntry e){io.execute(()->{try{String text=repo.readText(e.getGuestPath(),256*1024);post(()->new AlertDialog.Builder(activity).setTitle(e.getName()).setMessage(text).setPositiveButton("Close",null).show());}catch(Exception x){post(()->menu(e));}});}
    private void menu(DebianFileEntry e){String[] items={"Properties","Copy Path","Rename","Delete"};new AlertDialog.Builder(activity).setTitle(e.getName()).setItems(items,(d,w)->{if(w==0)properties(e);else if(w==1){ClipboardManager cm=(ClipboardManager)activity.getSystemService(Context.CLIPBOARD_SERVICE);cm.setPrimaryClip(android.content.ClipData.newPlainText("Debian path",e.getGuestPath()));}else if(w==2)rename(e);else confirmDelete(e);}).show();}
    private void properties(DebianFileEntry e){new AlertDialog.Builder(activity).setTitle("Properties").setMessage("Path: "+e.getGuestPath()+"\nType: "+(e.isDirectory()?"Directory":e.isSymbolicLink()?"Symlink":"File")+"\nSize: "+e.getSize()+" bytes\nModified: "+DateFormat.getDateTimeInstance().format(new Date(e.getLastModifiedMillis()))+"\nReadable: "+e.isReadable()+"\nWritable: "+e.isWritable()).setPositiveButton("Close",null).show();}
    private void rename(DebianFileEntry e){EditText in=new EditText(activity);in.setText(e.getName());new AlertDialog.Builder(activity).setTitle("Rename").setView(in).setNegativeButton("Cancel",null).setPositiveButton("Rename",(d,w)->io.execute(()->{try{String parent=path.equals("/")?"/":path;repo.rename(e.getGuestPath(),parent+"/"+in.getText());post(()->load(path));}catch(Exception x){post(()->toast(msg(x)));}})).show();}
    private void confirmDelete(DebianFileEntry e){new AlertDialog.Builder(activity).setTitle("Delete "+e.getName()+"?").setMessage("This changes the real Debian rootfs.").setNegativeButton("Cancel",null).setPositiveButton("Delete",(d,w)->io.execute(()->{try{repo.delete(e.getGuestPath());post(()->load(path));}catch(Exception x){post(()->toast(msg(x)));}})).show();}
    private void newMenu(){new AlertDialog.Builder(activity).setTitle("Create").setItems(new String[]{"Folder","Empty file"},(d,w)->create(w==0)).show();}
    private void create(boolean dir){EditText in=new EditText(activity);in.setHint("Name");new AlertDialog.Builder(activity).setTitle(dir?"Create folder":"Create empty file").setView(in).setNegativeButton("Cancel",null).setPositiveButton("Create",(d,w)->io.execute(()->{try{String p=(path.equals("/")?"":path)+"/"+in.getText();if(dir)repo.createDirectory(p);else repo.createFile(p);post(()->load(path));}catch(Exception x){post(()->toast(msg(x)));}})).show();}
    private void toast(String s){Toast.makeText(activity,s,Toast.LENGTH_LONG).show();} private String msg(Throwable t){while(t.getCause()!=null)t=t.getCause();return t.getMessage()==null?t.getClass().getSimpleName():t.getMessage();}
    boolean onBackPressedInView(){if(!back.isEmpty()){goBack();return true;} if(!"/".equals(path)){goUp();return true;} return false;}
    public void dispose(){disposed=true;io.shutdownNow();if(repo!=null)repo.close();}
}
