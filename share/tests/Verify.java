package com.fox.eagle3;

import java.io.File;
import java.util.*;
public class Verify {
    public static void main(String[] args)throws Exception{
        Set<String> seen=new HashSet<>();
        for(String[] row:Catalog.PACKS){
            if(!seen.add(row[1]))throw new AssertionError("duplicate");
            File f=Packs.obtain(new File(args[0]),row,false);
            RoadNet n=new RoadNet();
            if(!n.load(f))throw new AssertionError(f);
            RoadNet.Road r=n.roads.get(n.roads.size()/2);
            if(n.nearRoads(r.lat[0],r.lng[0],1400).isEmpty())throw new AssertionError(f);
            System.out.println(f.getName()+" "+n.roads.size());
        }
        if(seen.size()!=33)throw new AssertionError();
    }
}
