import router from './router'
import store from './store'
import { Message } from 'element-ui'
import NProgress from 'nprogress' // progress bar
import 'nprogress/nprogress.css' // progress bar style
import { getToken } from '@/utils/auth' // get token from cookie
import getPageTitle from '@/utils/get-page-title'

NProgress.configure({ showSpinner: false }) // NProgress Configuration

const whiteList = ['/login'] // no redirect whitelist

/** 这条路要不要权限。系统管理员放行，没写权限点的路登录即可进。 */
function allowed(route) {
  const need = route.meta && route.meta.permission
  if (!need) {
    return true
  }
  if (store.getters.isSuperAdmin) {
    return true
  }
  return (store.getters.permissions || []).indexOf(need) >= 0
}

router.beforeEach(async(to, from, next) => {
  // start progress bar
  NProgress.start()

  // set page title
  document.title = getPageTitle(to.meta.title)

  // determine whether the user has logged in
  const hasToken = getToken()

  if (hasToken) {
    if (to.path === '/login') {
      // if is logged in, redirect to the home page
      next({ path: '/' })
      NProgress.done()
    } else {
      const hasGetUserInfo = store.getters.name
      if (hasGetUserInfo) {
        // 菜单里已经看不见了，但直接敲地址还是能进来，这里再拦一道
        if (allowed(to)) {
          next()
        } else {
          next({ path: '/404' })
          NProgress.done()
        }
      } else {
        try {
          // get user info
          await store.dispatch('user/getInfo')

          next()
        } catch (error) {
          // remove token and go to login page to re-login
          await store.dispatch('user/resetToken')
          Message.error(error || 'Has Error')
          next(`/login?redirect=${to.path}`)
          NProgress.done()
        }
      }
    }
  } else {
    /* has no token*/

    if (whiteList.indexOf(to.path) !== -1) {
      // in the free login whitelist, go directly
      next()
    } else {
      // other pages that do not have permission to access are redirected to the login page.
      next(`/login?redirect=${to.path}`)
      NProgress.done()
    }
  }
})

router.afterEach(() => {
  // finish progress bar
  NProgress.done()
})

router.onError((error) => {
  NProgress.done()
  const msg = (error && (error.message || String(error))) || ''
  if (/ChunkLoadError|Loading (?:CSS )?chunk [\w-]+ failed|Unexpected token '<'/i.test(msg)) {
    const key = 'pilotacs_chunk_reload'
    const target = window.location.hash || window.location.pathname
    if (sessionStorage.getItem(key) !== target) {
      sessionStorage.setItem(key, target)
      window.location.reload()
    }
  }
})
