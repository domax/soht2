/* SOHT2 © Licensed under MIT 2025. */
import { type MouseEvent, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import Paper from '@mui/material/Paper';
import IconButton from '@mui/material/IconButton';
import MoreVertIcon from '@mui/icons-material/MoreVert';
import Box from '@mui/material/Box';
import Menu from '@mui/material/Menu';
import MenuItem from '@mui/material/MenuItem';
import ListItemIcon from '@mui/material/ListItemIcon';
import RefreshIcon from '@mui/icons-material/Refresh';
import ToggleOnIcon from '@mui/icons-material/ToggleOn';
import ToggleOffIcon from '@mui/icons-material/ToggleOff';
import LinkOffIcon from '@mui/icons-material/LinkOff';
import {
  DataGrid,
  getGridDateOperators,
  type GridColDef,
  type GridColumnVisibilityModel,
  type GridFilterModel,
  type GridPaginationModel,
  type GridSortModel,
} from '@mui/x-data-grid';
import {
  type ActiveFilter,
  type ActiveFilterInputValue,
  type ActiveRequestParams,
  type ActiveSortColumn,
  type ApiError,
  ConnectionApi,
  isActiveSortColumn,
  normalizeActiveFilter,
  type Soht2Connection,
  type TableSorting,
  toActiveFilterInputValue,
} from '../api/soht2Api';
import { getDataGridStyle, formatBytes, formatDateTime } from '../api/functions';
import { ConnectionChangedEvent, dispatchAppErrorEvent } from '../api/appEvents';
import { useDebounce, useEventListener, useInterval } from '../hooks';
import HeaderMenuButton from '../controls/HeaderMenuButton';
import ConnectionCloseDialog from './ConnectionCloseDialog';
import { useTheme } from '@mui/material/styles';
import DateTimeGridFilter from '../controls/DateTimeGridFilter';
import { NoRowsOverlay, LoadingOverlay } from '../controls/dataGridOverlays';

type ConnectionVisibilityColumn =
  | 'username'
  | 'clientHost'
  | 'targetHost'
  | 'targetPort'
  | 'openedAt'
  | 'bytesRead'
  | 'bytesWritten';
type ConnectionSortColumn = ActiveSortColumn;
export type ConnectionsSorting = TableSorting<ConnectionSortColumn>;

export const DEF_CONN_PG_SZ = 50;

export type ConnectionVisibility = { [K in ConnectionVisibilityColumn]?: boolean };

export type ConnectionFilter = {
  field: ConnectionSortColumn;
  operator: string;
  value?: ActiveFilterInputValue; // NOSONAR typescript:S4782
};

export type ConnectionPagination = { page: number; pageSize: number };

export type ConnectionSettings = {
  sorting: ConnectionsSorting;
  visibility: ConnectionVisibility;
  filters: ConnectionFilter[];
  autoRefresh: boolean;
  pagination?: ConnectionPagination;
};

function toConnectionFilters(m?: GridFilterModel): ConnectionFilter[] {
  return (m?.items ?? []).flatMap<ConnectionFilter>(({ field, operator, value }) =>
    isActiveSortColumn(field) ? [{ field, operator, value: toActiveFilterInputValue(value) }] : []
  );
}

// The server accepts one criterion; the community grid edits at most one filter item.
function toActiveFilter(filters: ConnectionFilter[]): ActiveFilter | null {
  return normalizeActiveFilter(filters[0]);
}

const sameFilter = (a: ActiveFilter | null, b: ActiveFilter | null) =>
  JSON.stringify(a) === JSON.stringify(b);

export default function ConnectionsTable({
  initSettings,
  onSettingsChange,
}: Readonly<{
  initSettings?: ConnectionSettings;
  onSettingsChange?: (s: ConnectionSettings) => void;
}>) {
  const theme = useTheme();

  const [connections, setConnections] = useState([] as Soht2Connection[]);
  const [rowCount, setRowCount] = useState(0);
  const [loading, setLoading] = useState(false);
  const [menuHeaderAnchor, setMenuHeaderAnchor] = useState<HTMLElement | null>(null);
  const [menuRowAnchor, setMenuRowAnchor] = useState<HTMLElement | null>(null);
  const [selectedConnection, setSelectedConnection] = useState<Soht2Connection | null>(null);
  const [sorting, setSorting] = useState(
    initSettings?.sorting ?? { column: null, direction: null }
  );
  const [visibility, setVisibility] = useState(initSettings?.visibility ?? {});
  const [filters, setFilters] = useState(initSettings?.filters ?? []);
  const [filterModel, setFilterModel] = useState<GridFilterModel>(() => ({
    items: (initSettings?.filters ?? []).map(f => ({ ...f })),
  }));
  const [appliedFilter, setAppliedFilter] = useState(() =>
    toActiveFilter(initSettings?.filters ?? [])
  );
  const [pagination, setPagination] = useState<ConnectionPagination>(() => ({
    page: Math.max(initSettings?.pagination?.page ?? 0, 0),
    pageSize: initSettings?.pagination?.pageSize ?? DEF_CONN_PG_SZ,
  }));

  const [autoRefresh, setAutoRefresh] = useState(initSettings?.autoRefresh ?? false);
  const [bypassCounter, setBypassCounter] = useState(0);

  const [closeConnectionOpen, setCloseConnectionOpen] = useState(false);

  const query = useMemo<ActiveRequestParams>(() => {
    const { column, direction } = sorting;
    return {
      pg: pagination.page,
      sz: pagination.pageSize,
      sort: column && direction ? `${column}:${direction}` : undefined,
      filter: appliedFilter,
    };
  }, [appliedFilter, pagination.page, pagination.pageSize, sorting]);
  const queryRef = useRef(query);

  // Only the latest request (by generation) may update rows, totals, page, loading, or errors.
  const generationRef = useRef(0);
  const inFlightRef = useRef<{ key: string; followUp: boolean } | null>(null);
  const skipKeyRef = useRef<string | null>(null);
  const mountedRef = useRef(false);

  const load = useCallback((q: ActiveRequestParams, followUp: boolean = false) => {
    const key = JSON.stringify(q);
    const inFlight = inFlightRef.current;
    if (inFlight?.key === key) {
      // Identical request already pending: reuse it, but refetch afterwards for change events.
      if (followUp) inFlight.followUp = true;
      return;
    }
    const generation = ++generationRef.current;
    const entry = { key, followUp: false };
    inFlightRef.current = entry;
    setLoading(true);
    const isCurrent = () => mountedRef.current && generation === generationRef.current;
    ConnectionApi.active(q)
      .then(res => {
        if (!isCurrent()) return;
        const page = q.pg ?? 0;
        const totalItems = res?.totalItems ?? 0;
        const totalPages = res?.totalPages ?? 0;
        if (totalPages > 0 && page >= totalPages) {
          // Requested page vanished: fetch the last valid page with the same query instead.
          entry.followUp = false;
          setPagination(p => ({ ...p, page: totalPages - 1 }));
          return;
        }
        if (totalPages === 0 && page > 0) {
          // Nothing matches: show the empty page 0 without fetching it again.
          entry.followUp = false;
          skipKeyRef.current = JSON.stringify({ ...q, pg: 0 });
          setPagination(p => ({ ...p, page: 0 }));
        }
        setConnections(res?.data ?? []);
        setRowCount(totalItems);
      })
      .catch(e => {
        if (isCurrent()) dispatchAppErrorEvent(e as ApiError);
      })
      .finally(() => {
        if (!isCurrent()) return;
        inFlightRef.current = null;
        setLoading(false);
        if (entry.followUp) load(queryRef.current);
      });
  }, []);

  useEffect(() => {
    const generation = generationRef;
    const inFlight = inFlightRef;
    mountedRef.current = true;
    return () => {
      // Invalidate pending requests so a remount (e.g. StrictMode) never accepts stale results.
      mountedRef.current = false;
      generation.current++;
      inFlight.current = null;
    };
  }, []);

  useEffect(() => {
    queryRef.current = query;
    const key = JSON.stringify(query);
    if (skipKeyRef.current === key) {
      skipKeyRef.current = null;
      return;
    }
    skipKeyRef.current = null;
    load(query);
  }, [load, query]);

  const refresh = useCallback(() => load(queryRef.current), [load]);
  useEventListener(ConnectionChangedEvent.TYPE, () => load(queryRef.current, true));

  const [setRefresh, cancelRefresh] = useInterval(5000, refresh);

  useEffect(() => {
    if (autoRefresh && !bypassCounter) setRefresh();
    return cancelRefresh;
  }, [autoRefresh, setRefresh, cancelRefresh, bypassCounter]);

  const handleBypassCounterOpen = useCallback(() => setBypassCounter(v => v + 1), []);
  const handleBypassCounterClose = useCallback(
    () => setBypassCounter(v => (v > 0 ? v - 1 : 0)),
    []
  );

  const handleMenuHeaderOpen = useCallback(
    (e: MouseEvent<HTMLElement>) => {
      handleBypassCounterOpen();
      setMenuHeaderAnchor(e.currentTarget);
    },
    [handleBypassCounterOpen]
  );
  const handleMenuHeaderClose = useCallback(() => {
    setMenuHeaderAnchor(null);
    handleBypassCounterClose();
  }, [handleBypassCounterClose]);
  const handleManualRefresh = useCallback(() => {
    handleMenuHeaderClose();
    refresh();
  }, [handleMenuHeaderClose, refresh]);
  const handleToggleAutoRefresh = useCallback(() => {
    setAutoRefresh(prev => !prev);
    handleMenuHeaderClose();
  }, [handleMenuHeaderClose]);

  const handleMenuRowOpen = useCallback((e: MouseEvent<HTMLElement>, conn: Soht2Connection) => {
    setSelectedConnection(conn);
    setMenuRowAnchor(e.currentTarget);
  }, []);
  const handleMenuRowClose = useCallback(() => setMenuRowAnchor(null), []);
  const handleCloseConnectionOpen = useCallback(() => {
    handleMenuRowClose();
    setCloseConnectionOpen(true);
  }, [handleMenuRowClose]);
  const handleCloseConnectionClose = useCallback(() => setCloseConnectionOpen(false), []);

  useEffect(() => {
    if (onSettingsChange)
      onSettingsChange({ sorting, visibility, filters, autoRefresh, pagination });
  }, [autoRefresh, filters, onSettingsChange, pagination, sorting, visibility]);

  const sortModel: GridSortModel = useMemo(() => {
    if (!sorting.column || !sorting.direction) return [];
    return [{ field: sorting.column, sort: sorting.direction }];
  }, [sorting]);
  const handleSortModelChange = useCallback((model: GridSortModel) => {
    const m = model?.[0];
    setSorting(
      m && isActiveSortColumn(m.field) && m.sort
        ? { column: m.field, direction: m.sort }
        : { column: null, direction: null }
    );
    setPagination(p => (p.page === 0 ? p : { ...p, page: 0 }));
  }, []);
  const handlePaginationModelChange = useCallback((m: GridPaginationModel) => {
    setPagination(p => {
      if (m.pageSize !== p.pageSize) return { page: 0, pageSize: m.pageSize };
      return m.page === p.page ? p : { ...p, page: m.page };
    });
  }, []);
  const handleColumnVisibilityModelChange = useCallback(
    (m: GridColumnVisibilityModel) => setVisibility(m as ConnectionVisibility),
    []
  );
  const handleFilterModelChange = useCallback((m: GridFilterModel) => {
    setFilterModel(m);
    setFilters(toConnectionFilters(m));
  }, []);

  // Apply only complete filters, after the same 700 ms debounce History uses.
  const applyFilters = useCallback(() => {
    const next = toActiveFilter(filters);
    if (sameFilter(appliedFilter, next)) return;
    setAppliedFilter(next);
    setPagination(p => (p.page === 0 ? p : { ...p, page: 0 }));
  }, [appliedFilter, filters]);
  useDebounce(700, applyFilters, [applyFilters]);

  const rows = useMemo(
    () => connections.map(c => ({ ...c, username: c.user?.username ?? '' })),
    [connections]
  );

  // noinspection JSUnusedGlobalSymbols
  const columns: GridColDef[] = useMemo(
    () => [
      {
        field: 'id',
        headerName: 'Connection ID',
        flex: 1.5,
        minWidth: 330,
        hideable: false,
        renderCell: ({ value }) => <pre style={{ margin: 0 }}>{value ?? ''}</pre>,
      },
      { field: 'username', headerName: 'User', flex: 0.7, minWidth: 120 },
      { field: 'clientHost', headerName: 'Client Host', flex: 0.7, minWidth: 120 },
      { field: 'targetHost', headerName: 'Target Host', flex: 0.7, minWidth: 120 },
      {
        field: 'targetPort',
        type: 'number',
        headerName: 'Target Port',
        flex: 0.3,
        minWidth: 100,
        align: 'right',
        valueGetter: Number,
        renderCell: ({ value }) => (value ? value.toString() : ''),
      },
      {
        field: 'openedAt',
        type: 'dateTime',
        headerName: 'Opened',
        flex: 0.5,
        minWidth: 150,
        valueGetter: value => new Date(value),
        renderCell: ({ value }) => (value ? formatDateTime(value) : ''),
        filterOperators: getGridDateOperators(true).map(operator => ({
          ...operator,
          InputComponent: operator.InputComponent ? DateTimeGridFilter : undefined,
        })),
      },
      {
        field: 'bytesRead',
        type: 'number',
        headerName: 'Read',
        flex: 0.5,
        minWidth: 120,
        valueGetter: Number,
        renderCell: ({ value }) => formatBytes(value ?? 0),
      },
      {
        field: 'bytesWritten',
        type: 'number',
        headerName: 'Written',
        flex: 0.5,
        minWidth: 120,
        valueGetter: Number,
        renderCell: ({ value }) => formatBytes(value ?? 0),
      },
      {
        field: '__rowActions',
        headerName: 'Row Actions',
        width: 60,
        align: 'right',
        headerAlign: 'right',
        sortable: false,
        filterable: false,
        disableColumnMenu: true,
        hideable: false,
        renderHeader: () => (
          <HeaderMenuButton
            menuHeaderAnchor={menuHeaderAnchor}
            handleMenuHeaderOpen={handleMenuHeaderOpen}
          />
        ),
        renderCell: ({ row }) => (
          <IconButton
            size="small"
            aria-label={`actions-${(row as Soht2Connection).id}`}
            aria-controls={menuRowAnchor ? 'user-row-menu' : undefined}
            aria-haspopup="true"
            onClick={e => handleMenuRowOpen(e, row as Soht2Connection)}>
            <MoreVertIcon />
          </IconButton>
        ),
      },
    ],
    [handleMenuHeaderOpen, handleMenuRowOpen, menuHeaderAnchor, menuRowAnchor]
  );

  const sx = useMemo(() => getDataGridStyle(theme), [theme]);

  return (
    <>
      <Paper sx={{ height: '100%', width: '100%', display: 'flex', flexDirection: 'column' }}>
        <Box sx={{ flex: 1, minHeight: 0 }}>
          <DataGrid
            columns={columns}
            rows={rows}
            getRowId={(row: Soht2Connection) => row.id}
            rowCount={rowCount}
            sortingMode="server"
            filterMode="server"
            paginationMode="server"
            loading={loading}
            sortModel={sortModel}
            filterModel={filterModel}
            paginationModel={pagination}
            onPaginationModelChange={handlePaginationModelChange}
            pageSizeOptions={[20, DEF_CONN_PG_SZ, 100]}
            columnVisibilityModel={visibility}
            onSortModelChange={handleSortModelChange}
            onColumnVisibilityModelChange={handleColumnVisibilityModelChange}
            onFilterModelChange={handleFilterModelChange}
            onMenuOpen={handleBypassCounterOpen}
            onMenuClose={handleBypassCounterClose}
            onPreferencePanelOpen={handleBypassCounterOpen}
            onPreferencePanelClose={handleBypassCounterClose}
            disableRowSelectionOnClick
            slots={{ noRowsOverlay: NoRowsOverlay, loadingOverlay: LoadingOverlay }}
            slotProps={{
              noRowsOverlay: { message: 'No active connections available to display.' },
            }}
            sx={sx}
          />
        </Box>
      </Paper>

      <Menu
        id="connections-header-menu"
        anchorEl={menuHeaderAnchor}
        open={!!menuHeaderAnchor}
        onClose={handleMenuHeaderClose}
        anchorOrigin={{ vertical: 'bottom', horizontal: 'right' }}
        transformOrigin={{ vertical: 'top', horizontal: 'right' }}
        keepMounted>
        <MenuItem onClick={handleManualRefresh} disabled={autoRefresh}>
          <ListItemIcon>
            <RefreshIcon fontSize="small" />
          </ListItemIcon>
          Refresh
        </MenuItem>
        <MenuItem onClick={handleToggleAutoRefresh}>
          <ListItemIcon>
            {autoRefresh ? <ToggleOffIcon fontSize="small" /> : <ToggleOnIcon fontSize="small" />}
          </ListItemIcon>
          {`Automatic Refresh ${autoRefresh ? 'Off' : 'On'}`}
        </MenuItem>
      </Menu>

      <Menu
        id="connection-row-menu"
        anchorEl={menuRowAnchor}
        open={!!menuRowAnchor}
        onClose={handleMenuRowClose}
        anchorOrigin={{ vertical: 'bottom', horizontal: 'right' }}
        transformOrigin={{ vertical: 'top', horizontal: 'right' }}
        keepMounted>
        <MenuItem onClick={handleCloseConnectionOpen} disabled={!selectedConnection}>
          <ListItemIcon>
            <LinkOffIcon fontSize="small" />
          </ListItemIcon>
          Close Connection
        </MenuItem>
      </Menu>

      <ConnectionCloseDialog
        open={closeConnectionOpen}
        connectionId={selectedConnection?.id}
        onClose={handleCloseConnectionClose}
      />
    </>
  );
}
