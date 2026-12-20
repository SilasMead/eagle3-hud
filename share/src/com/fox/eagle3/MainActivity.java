package com.fox.eagle3;

import android.app.*;
import android.content.Intent;
import android.os.*;
import android.view.*;
import android.widget.*;
import android.graphics.Color;
import android.location.*;
import android.content.pm.PackageManager;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

public final class MainActivity extends Activity implements LocationListener {
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private FrameLayout canvas;
    private TextView status;
    private HudView map;
    private NativeMapView nativeMap;
    private RoadNet roads;
    private LocationManager gps;
    private boolean resumed,busy,bundled;
    private String area="";
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final Runnable stale=()->{
        if(map!=null){map.hasFix=false;map.invalidate();status.setText("定位过期 · 等待新位置");}
    };
    private int dp(int v){return Math.round(v*getResources().getDisplayMetrics().density);}
    private void action(LinearLayout row,String text,Runnable r){
        Button b=new Button(this);b.setText(text);b.setTextSize(16);b.setOnClickListener(v->r.run());
        row.addView(b,new LinearLayout.LayoutParams(0,-1,1));
    }
    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        gps=(LocationManager)getSystemService(LOCATION_SERVICE);
        LinearLayout page=new LinearLayout(this);page.setOrientation(LinearLayout.VERTICAL);page.setBackgroundColor(0xff0b1521);
        status=new TextView(this);status.setTextColor(0xff87e6d2);status.setTextSize(17);status.setGravity(Gravity.CENTER);
        page.addView(status,-1,dp(42));
        canvas=new FrameLayout(this);page.addView(canvas,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout row=new LinearLayout(this);
        action(row,"离线路网",()->choose(false));action(row,"导入文件",this::pick);action(row,"下载地图",()->choose(true));
        action(row,"元境地图",this::nativeMode);action(row,"定位",this::locate);
        action(row,"退出",this::finish);page.addView(row,-1,dp(58));setContentView(page);
        status.setText("鹰眼地图   /   选择地图来源");
        TextView help=new TextView(this);help.setTextSize(20);help.setGravity(Gravity.CENTER);
        help.setText("本地路网    ·    导入或下载地区包，再点定位\n元境地图    ·    需要兼容的车机地图服务\n\n© OpenStreetMap contributors   ·   ODbL 1.0");
        canvas.addView(help);
        try{bundled=Arrays.asList(getAssets().list("")).contains("roads-chongqing.bin");}catch(IOException ignored){}
        String last=getPreferences(MODE_PRIVATE).getString("region",bundled?"chongqing":"");
        for(String[] r:Catalog.PACKS)if(r[1].equals(last)){load(r,false);break;}
    }
    private void pick(){
        if(busy)return;
        try{startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),71);}
        catch(RuntimeException e){status.setText("无系统文件选择器，请使用下载地图或电脑导入");}
    }
    @Override protected void onActivityResult(int code,int result,Intent data){
        super.onActivityResult(code,result,data);
        if(code!=71||result!=RESULT_OK||data==null||data.getData()==null||busy)return;
        android.net.Uri uri=data.getData();
        if(!"content".equals(uri.getScheme())){status.setText("请使用系统文件选择器");return;}
        String[] names=new String[Catalog.PACKS.length];
        for(int i=0;i<names.length;i++)names[i]=Catalog.PACKS[i][0]+"  "+Packs.name(Catalog.PACKS[i]);
        new AlertDialog.Builder(this).setTitle("选择文件对应地区，校验通过才保存")
            .setItems(names,(dialog,i)->load(Catalog.PACKS[i],false,uri)).show();
    }
    private void choose(boolean online){
        if(busy)return;
        String[] items=new String[Catalog.PACKS.length];
        for(int i=0;i<items.length;i++){
            String[] r=Catalog.PACKS[i];items[i]=r[0]+"    "+String.format(Locale.ROOT,"%.1f MiB",Long.parseLong(r[3])/1048576.);
        }
        new AlertDialog.Builder(this).setTitle(online?"从 GitHub 下载并校验":"打开本地路网")
            .setItems(items,(dialog,i)->load(Catalog.PACKS[i],online)).show();
    }
    private void load(String[] row,boolean online){load(row,online,null);}
    private void load(String[] row,boolean online,android.net.Uri uri){
        if(busy)return;
        clear();busy=true;status.setText(row[0]+" · "+(online?"正在校验或下载路网":"正在校验本地文件"));
        worker.execute(()->{
            try{
                File dir=getExternalFilesDir(null);
                if(dir==null)dir=getFilesDir();
                File f;
                if(uri!=null){
                    try(InputStream in=getContentResolver().openInputStream(uri)){f=Packs.save(dir,row,in);}
                }else if(bundled&&"chongqing".equals(row[1])&&!Packs.valid(new File(dir,Packs.name(row)),row)){
                    try(InputStream in=getAssets().open(Packs.name(row))){f=Packs.save(dir,row,in);}
                }else f=Packs.obtain(dir,row,online);
                RoadNet net=new RoadNet();
                if(!net.load(f)||net.roads.isEmpty())throw new IOException("解析失败或内存不足");
                runOnUiThread(()->{
                    if(isDestroyed()||isFinishing())return;
                    getPreferences(MODE_PRIVATE).edit().putString("region",row[1]).apply();
                    busy=false;roads=net;area=row[0];
                    map=new HudView(this);canvas.addView(map);
                    RoadNet.Road r=net.roads.get(net.roads.size()/2);
                    map.carLat=r.lat[0];map.carLng=r.lng[0];map.hasFix=true;
                    map.fixMs=System.currentTimeMillis();map.nearRoads=net.nearRoads(map.carLat,map.carLng,1400);
                    status.setText(area+" · 路网示例位置，点定位切换实况   © OpenStreetMap contributors");
                });
            }catch(Exception|OutOfMemoryError e){
                runOnUiThread(()->{busy=false;status.setText("打开失败 · "+(e instanceof IOException?e.getMessage():"内存或网络不可用"));});
            }
        });
    }
    private void nativeMode(){
        if(busy)return;
        clear();
        try{getPackageManager().getPackageInfo("com.baic.icc.bmap",0);}
        catch(PackageManager.NameNotFoundException e){status.setText("未找到元境地图，请选择离线路网");return;}
        nativeMap=new NativeMapView(this);nativeMap.setEagle(true);nativeMap.setPassthrough(true);
        canvas.addView(nativeMap);status.setText("元境地图 · 若无画面，请返回离线路网");
    }
    private void locate(){
        if(map==null){status.setText(busy?"路网加载中":"请先打开离线路网");return;}
        if(checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED){
            requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION,android.Manifest.permission.ACCESS_COARSE_LOCATION},7);return;
        }
        map.hasFix=false;map.invalidate();status.setText("正在等待卫星定位");
        try{gps.requestLocationUpdates(LocationManager.GPS_PROVIDER,1000,0,this);}
        catch(RuntimeException ex){status.setText("定位不可用");}
    }
    @Override public void onRequestPermissionsResult(int code,String[] p,int[] grants){
        super.onRequestPermissionsResult(code,p,grants);
        if(code==7&&grants.length>0&&grants[0]==0&&resumed)locate();else status.setText("请核对定位授权，再点定位");
    }
    @Override public void onLocationChanged(Location l){
        if(!resumed||map==null)return;
        long age=(SystemClock.elapsedRealtimeNanos()-l.getElapsedRealtimeNanos())/1000000L;
        if(age<0||age>=5000)return;
        map.carLat=l.getLatitude();map.carLng=l.getLongitude();map.fixMs=System.currentTimeMillis()-age;
        map.gpsSpeedMps=l.hasSpeed()?l.getSpeed():0;map.bearingValid=l.hasBearing();
        if(l.hasBearing())map.bearing=l.getBearing();
        map.nearRoads=roads.nearRoads(map.carLat,map.carLng,1500);map.hasFix=true;map.invalidate();
        status.setText(area+(map.nearRoads.isEmpty()?" · 附近无路网，检查地区":" · 卫星定位")+"   © OpenStreetMap contributors");
        ui.removeCallbacks(stale);ui.postDelayed(stale,5000-age);
    }
    @Override public void onProviderDisabled(String s){stale.run();}
    @Override public void onProviderEnabled(String s){}
    @Override public void onStatusChanged(String s,int i,Bundle b){}
    private void stopGps(){ui.removeCallbacks(stale);try{gps.removeUpdates(this);}catch(RuntimeException ignored){}}
    private void clear(){
        stopGps();if(nativeMap!=null){nativeMap.shutdown();nativeMap.onPause();nativeMap=null;}
        canvas.removeAllViews();map=null;roads=null;
    }
    @Override protected void onResume(){super.onResume();resumed=true;}
    @Override protected void onPause(){
        resumed=false;stopGps();
        if(nativeMap!=null){clear();status.setText("元境已释放，点元境地图重新打开");}
        if(map!=null){map.hasFix=false;map.invalidate();status.setText("定位已暂停，点定位继续");}
        super.onPause();
    }
    @Override protected void onDestroy(){clear();worker.shutdownNow();super.onDestroy();}
}
