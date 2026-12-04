export const staticDelivery = false;
export const desk = () => import('./desk').then(m => m.Desk);
export const operatorRoutes = [{ path: 'operator', loadComponent: () => import('./operator').then(m => m.Operator) }];
