package com.fox.eagle3;

import java.io.*;
import java.net.*;
import java.security.*;
import java.util.Locale;

final class Packs {
    static final String ROOT="https://github.com/SilasMead/eagle3-maps/releases/download/v1/";
    static String name(String[] row){return "roads-"+row[1]+".bin";}
    static boolean valid(File f,String[] row)throws Exception{
        if(!f.isFile()||f.length()!=Long.parseLong(row[3]))return false;
        MessageDigest sha=MessageDigest.getInstance("SHA-256");
        try(InputStream in=new FileInputStream(f)){
            byte[] b=new byte[65536];
            for(int n;(n=in.read(b))!=-1;)sha.update(b,0,n);
        }
        StringBuilder s=new StringBuilder();
        for(byte v:sha.digest())s.append(String.format(Locale.ROOT,"%02x",v&255));
        return s.toString().equals(row[2]);
    }
    static File obtain(File dir,String[] row,boolean online)throws Exception{
        if(dir==null)throw new IOException("存储不可用");
        File dest=new File(dir,name(row));
        if(valid(dest,row))return dest;
        if(!online)throw new IOException("本地包缺失或校验失败，请下载或重新导入");
        HttpURLConnection c=(HttpURLConnection)new URL(ROOT+name(row)).openConnection();
        c.setConnectTimeout(15000); c.setReadTimeout(30000);
        try{
            if(c.getResponseCode()!=200)throw new IOException("下载失败 "+c.getResponseCode());
            try(InputStream in=c.getInputStream()){return save(dir,row,in);}
        }finally{c.disconnect();}
    }
    static File save(File dir,String[] row,InputStream in)throws Exception{
        if(dir==null||in==null)throw new IOException("无法读取或保存文件");
        File dest=new File(dir,name(row));
        File tmp=File.createTempFile("roads",".part",dir);
        try{
            try(OutputStream out=new FileOutputStream(tmp)){
                byte[] b=new byte[65536];long total=0,limit=Long.parseLong(row[3]);
                for(int n;(n=in.read(b))!=-1;){
                    if(Thread.currentThread().isInterrupted()||(total+=n)>limit)throw new IOException("下载中断或长度异常");
                    out.write(b,0,n);
                }
            }
            if(!valid(tmp,row)||!tmp.renameTo(dest))throw new IOException("地图包校验或保存失败");
            return dest;
        }finally{tmp.delete();}
    }
}
