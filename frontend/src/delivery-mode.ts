export const staticDelivery = false;
export const operatorRoutes = [{ path: 'operator', loadComponent: () => import('./operator').then(m => m.Operator) }];
