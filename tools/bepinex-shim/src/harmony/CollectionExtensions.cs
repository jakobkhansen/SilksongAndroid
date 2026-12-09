// HarmonyLib.CollectionExtensions: Harmony's small sequence helpers.
//
// Nothing to do with patching. Plugins pick these up because 0Harmony is
// already referenced and `Do` reads better than a foreach, so a plugin that
// uses one is otherwise refused for a type this build does not have.

using System;
using System.Collections.Generic;
using System.Linq;

namespace HarmonyLib
{
    public static class CollectionExtensions
    {
        public static void Do<T>(this IEnumerable<T> sequence, Action<T> action)
        {
            if (sequence == null) return;
            foreach (var item in sequence) action(item);
        }

        public static void DoIf<T>(this IEnumerable<T> sequence, Func<T, bool> condition, Action<T> action)
        {
            sequence.Where(condition).Do(action);
        }

        public static IEnumerable<T> AddItem<T>(this IEnumerable<T> sequence, T item)
        {
            return (sequence ?? Enumerable.Empty<T>()).Concat(new[] { item });
        }

        public static T[] AddToArray<T>(this T[] sequence, T item)
        {
            return AddItem(sequence, item).ToArray();
        }

        public static T[] AddRangeToArray<T>(this T[] sequence, T[] items)
        {
            return (sequence ?? Enumerable.Empty<T>()).Concat(items ?? Enumerable.Empty<T>()).ToArray();
        }
    }
}
