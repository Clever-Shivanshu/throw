import React, { useMemo, useState } from 'react';
import {
  ScrollView,
  StyleSheet,
  Text,
  TouchableOpacity,
  View,
} from 'react-native';
import {
  AnimatedEntrance,
  PressScaleButton,
} from '../components/AnimatedProgress';
import { AtmosphereBackdrop } from '../components/AtmosphereBackdrop';
import {
  ArrowDownIcon,
  ArrowUpIcon,
  BackArrowIcon,
  ClockIcon,
} from '../components/MinimalIcons';
import { TransferHistoryItem } from '../native/ThrowNearby';
import { useTheme } from '../theme/brand';
import { formatBytes } from '../utils/format';

interface HistoryScreenProps {
  items: TransferHistoryItem[];
  onRefresh: () => void;
  onClear: () => void;
  onOpenItem: (item: TransferHistoryItem) => void;
  onBack: () => void;
}

type FilterKey = 'all' | 'sent' | 'received' | 'air' | 'anywhere';

function formatHistoryDate(ts: number): string {
  if (!ts) return '';
  const d = new Date(ts);
  const now = new Date();
  const isToday =
    d.getDate() === now.getDate() &&
    d.getMonth() === now.getMonth() &&
    d.getFullYear() === now.getFullYear();
  const hh = `${d.getHours()}`.padStart(2, '0');
  const mm = `${d.getMinutes()}`.padStart(2, '0');
  if (isToday) return `Today, ${hh}:${mm}`;
  const months = [
    'Jan',
    'Feb',
    'Mar',
    'Apr',
    'May',
    'Jun',
    'Jul',
    'Aug',
    'Sep',
    'Oct',
    'Nov',
    'Dec',
  ];
  return `${d.getDate()} ${months[d.getMonth()]}, ${hh}:${mm}`;
}

export function HistoryScreen({
  items,
  onClear,
  onOpenItem,
  onBack,
}: HistoryScreenProps) {
  const { palette } = useTheme();
  const [filter, setFilter] = useState<FilterKey>('all');

  const filtered = useMemo(() => {
    switch (filter) {
      case 'sent':
        return items.filter(i => i.direction === 'sent');
      case 'received':
        return items.filter(i => i.direction === 'received');
      case 'air':
        return items.filter(i => i.viaAir);
      case 'anywhere':
        return items.filter(i => i.viaAnywhere);
      default:
        return items;
    }
  }, [items, filter]);

  const totalTransferredBytes = useMemo(
    () => items.reduce((s, i) => s + (i.size || 0), 0),
    [items],
  );

  return (
    <View style={[styles.root, { backgroundColor: palette.bg }]}>
      <ScrollView
        contentContainerStyle={styles.scroll}
        showsVerticalScrollIndicator={false}>
        <AtmosphereBackdrop height={280} />

        {/* Header */}
        <View style={styles.topBar}>
          <TouchableOpacity
            style={styles.topCircleBtn}
            onPress={onBack}
            activeOpacity={0.8}
            accessibilityLabel="Back">
            <BackArrowIcon color="#FFFFFF" size={18} />
          </TouchableOpacity>

          <View style={styles.headerCapsule}>
            <ClockIcon color="#FFFFFF" size={14} />
            <Text style={styles.headerCapsuleText}>Transfer History</Text>
          </View>

          {items.length > 0 ? (
            <TouchableOpacity
              style={styles.clearBtn}
              onPress={onClear}
              activeOpacity={0.8}>
              <Text style={styles.clearBtnText}>Clear</Text>
            </TouchableOpacity>
          ) : (
            <View style={styles.topSpacer} />
          )}
        </View>

        {/* Hero Summary */}
        <AnimatedEntrance delay={20}>
          <View style={styles.heroWrap}>
            <Text style={styles.heroEyebrow}>
              {items.length} {items.length === 1 ? 'transfer' : 'transfers'} saved locally
            </Text>
            <Text style={styles.heroValue}>
              {items.length > 0 ? formatBytes(totalTransferredBytes) : 'Empty'}
            </Text>
          </View>
        </AnimatedEntrance>

        {/* Filter Pills */}
        <AnimatedEntrance delay={60}>
          <View style={styles.filterRow}>
            {(
              [
                { key: 'all', label: 'All' },
                { key: 'sent', label: 'Sent' },
                { key: 'received', label: 'Received' },
                { key: 'air', label: 'Air' },
                { key: 'anywhere', label: 'Far' },
              ] as { key: FilterKey; label: string }[]
            ).map(tab => {
              const active = filter === tab.key;
              return (
                <TouchableOpacity
                  key={tab.key}
                  style={[
                    styles.filterPill,
                    {
                      backgroundColor: active
                        ? palette.red
                        : palette.surface,
                      borderColor: active ? palette.red : palette.border,
                    },
                  ]}
                  onPress={() => setFilter(tab.key)}
                  activeOpacity={0.8}>
                  <Text
                    style={[
                      styles.filterText,
                      { color: active ? '#FFFFFF' : palette.ink },
                    ]}>
                    {tab.label}
                  </Text>
                </TouchableOpacity>
              );
            })}
          </View>
        </AnimatedEntrance>

        {/* List Card */}
        <AnimatedEntrance delay={100}>
          <View
            style={[
              styles.card,
              { backgroundColor: palette.surface, borderColor: palette.border },
            ]}>
            {filtered.length === 0 ? (
              <View style={styles.emptyBox}>
                <View
                  style={[
                    styles.emptyIconCircle,
                    { backgroundColor: palette.surfaceAlt },
                  ]}>
                  <ClockIcon color={palette.inkSecondary} size={22} />
                </View>
                <Text style={[styles.emptyTitle, { color: palette.ink }]}>
                  No transfers recorded
                </Text>
                <Text style={[styles.emptySub, { color: palette.inkSecondary }]}>
                  Files, videos, PDFs, and links you send or receive appear
                  here automatically.
                </Text>
                <PressScaleButton
                  style={[styles.backHomePill, { backgroundColor: palette.red }]}
                  onPress={onBack}>
                  <Text style={styles.backHomeText}>Back to Home</Text>
                </PressScaleButton>
              </View>
            ) : (
              filtered.map((item, idx) => {
                const isSent = item.direction === 'sent';
                const canOpen = !isSent && Boolean(item.uri);
                return (
                  <TouchableOpacity
                    key={`${item.id}-${idx}`}
                    style={[
                      styles.row,
                      idx > 0 && {
                        borderTopWidth: StyleSheet.hairlineWidth,
                        borderTopColor: palette.border,
                      },
                    ]}
                    disabled={!canOpen}
                    onPress={() => canOpen && onOpenItem(item)}
                    activeOpacity={0.76}>
                    <View
                      style={[
                        styles.rowIcon,
                        {
                          backgroundColor: isSent
                            ? palette.redSoft
                            : palette.surfaceAlt,
                        },
                      ]}>
                      {isSent ? (
                        <ArrowUpIcon color={palette.red} size={16} />
                      ) : (
                        <ArrowDownIcon color={palette.ink} size={16} />
                      )}
                    </View>

                    <View style={styles.rowCenter}>
                      <View style={styles.titleLine}>
                        <Text
                          style={[styles.rowTitle, { color: palette.ink }]}
                          numberOfLines={1}>
                          {item.title}
                        </Text>
                        {item.viaAir && (
                          <View
                            style={[
                              styles.airTag,
                              { backgroundColor: palette.redTint },
                            ]}>
                            <Text
                              style={[
                                styles.airTagText,
                                { color: palette.redDeep },
                              ]}>
                              AIR
                            </Text>
                          </View>
                        )}
                        {item.viaAnywhere && (
                          <View
                            style={[
                              styles.airTag,
                              { backgroundColor: palette.redTint },
                            ]}>
                            <Text
                              style={[
                                styles.airTagText,
                                { color: palette.redDeep },
                              ]}>
                              FAR
                            </Text>
                          </View>
                        )}
                      </View>
                      <Text
                        style={[styles.rowSub, { color: palette.inkSecondary }]}
                        numberOfLines={1}>
                        {formatHistoryDate(item.timestampMs)} · {item.subtitle}
                      </Text>
                    </View>

                    <View style={styles.rowRight}>
                      <Text
                        style={[
                          styles.rowSize,
                          { color: isSent ? palette.ink : palette.redDeep },
                        ]}>
                        {item.size > 1
                          ? `${isSent ? '-' : '+'}${formatBytes(item.size)}`
                          : 'Link'}
                      </Text>
                      <Text style={[styles.rowState, { color: palette.inkSubtle }]}>
                        {isSent ? 'Sent' : canOpen ? 'Open' : 'Saved'}
                      </Text>
                    </View>
                  </TouchableOpacity>
                );
              })
            )}
          </View>
        </AnimatedEntrance>
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1 },
  scroll: {
    paddingHorizontal: 16,
    paddingTop: 14,
    paddingBottom: 28,
    gap: 14,
  },
  topBar: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
  topCircleBtn: {
    width: 38,
    height: 38,
    borderRadius: 19,
    backgroundColor: 'rgba(255,255,255,0.22)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.24)',
    alignItems: 'center',
    justifyContent: 'center',
  },
  topSpacer: {
    width: 38,
    height: 38,
  },
  headerCapsule: {
    height: 36,
    paddingHorizontal: 16,
    borderRadius: 18,
    backgroundColor: 'rgba(255,255,255,0.22)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.26)',
    flexDirection: 'row',
    alignItems: 'center',
    gap: 7,
  },
  headerCapsuleText: {
    fontSize: 13,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  clearBtn: {
    height: 36,
    paddingHorizontal: 14,
    borderRadius: 18,
    backgroundColor: 'rgba(255,255,255,0.22)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.24)',
    alignItems: 'center',
    justifyContent: 'center',
  },
  clearBtnText: {
    fontSize: 12,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  heroWrap: {
    alignItems: 'center',
    paddingTop: 16,
    paddingBottom: 10,
  },
  heroEyebrow: {
    fontSize: 13,
    fontWeight: '600',
    color: 'rgba(255,255,255,0.85)',
  },
  heroValue: {
    marginTop: 4,
    fontSize: 38,
    fontWeight: '800',
    color: '#FFFFFF',
    letterSpacing: -1,
  },
  filterRow: {
    flexDirection: 'row',
    gap: 8,
  },
  filterPill: {
    flex: 1,
    height: 38,
    borderRadius: 999,
    borderWidth: 1,
    alignItems: 'center',
    justifyContent: 'center',
  },
  filterText: {
    fontSize: 13,
    fontWeight: '700',
  },
  card: {
    borderRadius: 22,
    borderWidth: 1,
    paddingHorizontal: 16,
    paddingVertical: 6,
  },
  emptyBox: {
    alignItems: 'center',
    paddingVertical: 28,
    paddingHorizontal: 12,
    gap: 10,
  },
  emptyIconCircle: {
    width: 52,
    height: 52,
    borderRadius: 26,
    alignItems: 'center',
    justifyContent: 'center',
  },
  emptyTitle: {
    fontSize: 16,
    fontWeight: '700',
  },
  emptySub: {
    fontSize: 13,
    lineHeight: 19,
    textAlign: 'center',
  },
  backHomePill: {
    marginTop: 6,
    paddingHorizontal: 20,
    paddingVertical: 11,
    borderRadius: 999,
  },
  backHomeText: {
    fontSize: 13,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
    paddingVertical: 14,
  },
  rowIcon: {
    width: 40,
    height: 40,
    borderRadius: 20,
    alignItems: 'center',
    justifyContent: 'center',
  },
  rowCenter: {
    flex: 1,
    gap: 3,
  },
  titleLine: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
  },
  rowTitle: {
    flexShrink: 1,
    fontSize: 14,
    fontWeight: '600',
  },
  airTag: {
    paddingHorizontal: 6,
    paddingVertical: 2,
    borderRadius: 6,
  },
  airTagText: {
    fontSize: 9,
    fontWeight: '800',
    letterSpacing: 0.4,
  },
  rowSub: {
    fontSize: 12,
  },
  rowRight: {
    alignItems: 'flex-end',
    gap: 2,
  },
  rowSize: {
    fontSize: 13,
    fontWeight: '700',
    fontVariant: ['tabular-nums'],
  },
  rowState: {
    fontSize: 11,
    fontWeight: '500',
  },
});
