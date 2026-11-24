import { Page, Node, Notify, Modal, Ajax, Translator } from 'core';
import { css, safeHtml, config, locale, urlValue } from 'core';
import { CLIENT_ID, startLogin } from '../signin.js';
css('login');
await locale('default');

const URL_TO_CHECK = "/api/contributor/check";

/* ======================
 * Rules for login:
 *
 * 0) check the return signals on /panel
 *     0.1) if an error is present, show the error
 *     0.2) if a PKCE code is present, verify state, exchange it at /oidc/token for a token, store it, go to 3
 *     0.3) if that code returns from linking a provider on the profile page, exchange it at /oidc/token with
 *          the current token: nothing new is issued, the current token stays in use, go to 3 on the profile page
 *     0.4) else go to 1
 *
 * 1) check if there is a token in localStorage or sessionStorage
 *     1.1) if yes, go to 3
 *     1.2) else go to 2
 *
 * 2) get local provider and display login form
 *     2.1) when click on button, generate a PKCE verifier/challenge and redirect to the login url. Upon completion it will end up back here, go to 0
 *
 * 3) check if the token is valid
 *     3.1) if not, remove it from local storage and go to 2
 *     3.2) if yes, check if access is granted
 *         3.2.1) if no, go to 2
 *         3.2.2) if yes redirect the user to the home screen
 *
 * ======================
 */

class LoginPage extends Page
{
	async show()
	{
		var _ok, _nok;
		this.grantor = new Promise((ok, nok) =>
		{
			_ok = ok;
			_nok = nok;
		});
		this.grantor.ok = _ok;
		this.grantor.nok = _nok;
		
		this.dom.classList.add('login');
		this.dom.appendChild(Node.div({className: 'wait', id: 'login_panel'}));
		document.body.appendChild(this.dom);
		
		this.rule_0();
		return this.grantor;
	}
	
	rule_0()
	{
		// returning from the RP: an error or a one-time PKCE code lands here on /panel
		var error = urlValue('error');
		if( error )
		{
			var linking = sessionStorage.getItem('pkce_link') === 'true';
			sessionStorage.removeItem('pkce_verifier');
			sessionStorage.removeItem('pkce_state');
			sessionStorage.removeItem('pkce_link');
			this.cleanUrl(linking ? '#me' : null);
			this.rule_error(error, linking);
			return;
		}

		var code = urlValue('code');
		if( code )
		{
			this.rule_pkce(code);
			return;
		}

		this.rule_1();
	}

	cleanUrl(hash)
	{
		try { history.replaceState(null, document.title, location.pathname + (hash || location.hash)); } catch(e) { /* ignore */ }
	}

	rule_pkce(code)
	{
		var self = this;
		var div = document.getElementById('login_panel');
		div.classList.add('wait');
		while(div.firstChild) div.firstChild.remove();

		var verifier = sessionStorage.getItem('pkce_verifier');
		var expected = sessionStorage.getItem('pkce_state');
		var returned = urlValue('state');
		var linking = sessionStorage.getItem('pkce_link') === 'true';
		sessionStorage.removeItem('pkce_verifier');
		sessionStorage.removeItem('pkce_state');
		sessionStorage.removeItem('pkce_link');
		// a link started from the profile page comes back to it
		this.cleanUrl(linking ? '#me' : null);

		if( !verifier || !returned || returned !== expected )
		{
			this.rule_error(null, linking);
			return;
		}

		if( linking )
		{
			this.rule_link(code, verifier);
			return;
		}

		Ajax.post("/oidc/token", {data: {client_id: CLIENT_ID, code: code, code_verifier: verifier}}).then((result) =>
		{
			var token = result.response.access_token;
			var storage = sessionStorage.getItem('remember') === 'true' ? localStorage : sessionStorage;
			storage.setItem('utoken', token);
			self.rule_3(token);
		}, (error) =>
		{
			self.rule_error(null, false);
		});
	}

	rule_link(code, verifier)
	{
		var self = this;

		// a link is completed by the session that started it: the exchange carries the current token and issues none
		var token = localStorage.getItem('utoken') || sessionStorage.getItem('utoken');
		if( !token )
		{
			this.rule_error(null, true);
			return;
		}

		Ajax.authorization = 'Bearer ' + token;
		Ajax.post("/oidc/token", {data: {client_id: CLIENT_ID, code: code, code_verifier: verifier}}).then((result) =>
		{
			if( !result.response || !result.response.linked )
			{
				self.rule_error(null, true);
				return;
			}
			self.linked = true;
			self.rule_3(token);
		}, (error) =>
		{
			self.rule_error(error.response && error.response.error === 'already_linked' ? 'already_linked' : null, true);
		});
	}

	rule_error(error, linking)
	{
		var self = this;
		var div = document.getElementById('login_panel');
		div.classList.remove('wait');
		while(div.firstChild) div.firstChild.remove();

		div.append(
			// an account already holds the login of this sign-in: its owner must link the provider from that account
			// an external identity already bound to another account cannot be linked to this one
			Node.p({className: 'error'}, Translator.get(
				linking ? (error === 'already_linked' ? 'login.error.linked' : 'login.link.error') :
				error === 'account_exists' ? 'login.error.exists' :
				'login.error.auth')),
			// a failed link leaves the current session untouched: go back to the profile page with it
			linking ?
				Node.button({className: 'raised', click: function(e)
				{
					e.stopImmediatePropagation();
					e.preventDefault();
					self.cleanUrl('#me');
					self.rule_1();
				}}, Translator.get('login.link.back')) :
				Node.button({className: 'raised', click: function(e)
				{
					e.stopImmediatePropagation();
					e.preventDefault();
					self.rule_2_display();
				}}, Translator.get('login.login'))
		);
	}
	
	rule_1()
	{
		var token = localStorage.getItem('utoken') || sessionStorage.getItem('utoken');
		if( token )
			this.rule_3(token);
		else
			this.rule_2_display();
	}
	
	rule_2_display(username)
	{
		var self = this;
		var div = document.getElementById('login_panel');
		div.classList.add('wait');
		while(div.firstChild) div.firstChild.remove();
		
		Ajax.get("/oidc/local").then((response) =>
		{
			if( !!username )
			{
				div.append(
					Node.p(Translator.get("login.welcome", safeHtml(username))),
					Node.p({className: 'warning'}, Translator.get("login.no_access"))
				);
			}
			else
				div.append(Translator.get("login.required"));
						
			div.append(
				Node.label({className: 'remember'}, [
					Node.input({type: 'checkbox', id: 'remember_me', checked: false}),
					Translator.get('login.remember')
				]),
				Node.button({className: 'raised', click: function(e)
				{
					e.stopImmediatePropagation();
					e.preventDefault();
					startLogin(response.response.login_redirect, document.getElementById('remember_me').checked);
				}}, Translator.get('login.login'))
			);
			div.classList.remove('wait');
		}, (error) =>
		{
			div.append(Node.p({className: 'error'}, Translator.get('login.error.fetch')));
			div.classList.remove('wait');
		});
	}
	
	rule_3(token)
	{
		var self = this;
		var div = document.getElementById('login_panel');
		div.classList.add('wait');
		while(div.firstChild) div.firstChild.remove();
		
		Ajax.authorization = 'Bearer ' + token;
		Ajax.get("/api/security/me").then((result) =>
		{
			if( !!result.response.anonymous ) { self.rule_2_display(); return; }
			
			config.user = result.response;
			config.user.level =
				result.response.roles.find(r => r.id == '22200000-2200000000000000') ? 'contributor' :
				result.response.roles.find(r => r.id == '22200000-2100000000000000') ? 'manager' :
				'other';

			Ajax.post("/api/security/check", {data: {scope: 'http', context: JSON.stringify({path: URL_TO_CHECK})}}).then((result) =>
			{
				if( !!result.response.granted )
				{
					self.dom.classList.remove('wait');
					self.dom.remove();
					self.grantor.ok();
					if( self.linked ) Notify.success(Translator.get('login.link.success'));
					self.linked = false;
				}
				else
					self.rule_2_display(config.user.name);
			}, (error) =>
			{
				div.append(Node.p({className: 'error'}, Translator.get('login.error.fetch')));
				div.classList.remove('wait');
			});
		}, (error) =>
		{
			div.append(Node.p({className: 'error'}, Translator.get('login.error.fetch')));
			div.classList.remove('wait');
		});
	}
}

const page = new LoginPage();
export { page as default };
