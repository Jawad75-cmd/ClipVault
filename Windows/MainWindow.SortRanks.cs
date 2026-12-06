using System;
using System.Collections.Generic;
using System.Linq;

namespace ClipVault
{
    public partial class MainWindow
    {
        private readonly record struct SortRank(long Id, long Rank);
        private static List<SortRank> PlanReorderRanks(List<SortRank> original, long source, long destination, bool after)
        {
            var order = original.ToList();
            int old = order.FindIndex(x => x.Id == source);
            if (old < 0 || source == destination) return new();
            var moved = order[old]; order.RemoveAt(old);
            int target = order.FindIndex(x => x.Id == destination);
            if (target < 0) return new();
            int index = target + (after ? 1 : 0); order.Insert(index, moved);
            if (order.Select(x => x.Id).SequenceEqual(original.Select(x => x.Id))) return new();
            SortRank? previous = index > 0 ? order[index-1] : null;
            SortRank? next = index+1 < order.Count ? order[index+1] : null;
            var candidates = new List<decimal>();
            if (previous is SortRank p && next is SortRank n) candidates.Add(p.Rank + ((decimal)n.Rank-p.Rank)/2);
            if (previous is SortRank left && next == null) candidates.Add((decimal)left.Rank+1024);
            if (next is SortRank right && previous == null) candidates.Add((decimal)right.Rank-1024);
            foreach(decimal candidate in candidates)
            {
                if(candidate<long.MinValue || candidate>long.MaxValue)continue;
                var rank = new SortRank(source,(long)candidate);
                if((previous == null || previous.Value.Rank<rank.Rank) &&
                   (next == null || rank.Rank<next.Value.Rank))return new(){rank};
            }
            // Dense legacy ranks can lack an integer slot. Re-space the smallest
            // neighboring window with room; update timestamps only where ranks change.
            var before = original.ToDictionary(x=>x.Id,x=>x.Rank);
            for(int radius=1;radius<order.Count;radius++)
            foreach(var window in new[]{(Lo:Math.Max(0,index-radius),Hi:index),(Lo:index,Hi:Math.Min(order.Count-1,index+radius))})
            {
                int loIndex=window.Lo,hiIndex=window.Hi,length=hiIndex-loIndex+1;
                decimal lo=loIndex>0?order[loIndex-1].Rank:(decimal)long.MinValue-1;
                decimal hi=hiIndex+1<order.Count?order[hiIndex+1].Rank:(decimal)long.MaxValue+1;
                long step=(long)Math.Min(1024m,Math.Floor((hi-lo)/(length+1)));
                if(step<1)continue;
                decimal start=loIndex==0 ? (hiIndex==order.Count-1 ? -(decimal)step*length/2 : hi-(decimal)step*length) : lo+step;
                start=Math.Floor(start);
                var result=new List<SortRank>();
                for(int i=0;i<length;i++)
                {
                    var value=new SortRank(order[loIndex+i].Id,(long)(start+(decimal)step*i));
                    if(before[value.Id]!=value.Rank)result.Add(value);
                }
                return result;
            }
            throw new InvalidOperationException("No space for clipboard ordering.");
        }
    }
}
